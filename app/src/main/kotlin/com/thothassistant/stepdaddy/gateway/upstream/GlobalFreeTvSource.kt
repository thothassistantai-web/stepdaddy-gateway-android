package com.thothassistant.stepdaddy.gateway.upstream

import android.util.Log
import com.thothassistant.stepdaddy.gateway.model.Channel
import com.thothassistant.stepdaddy.gateway.model.SupplementChannel
import java.security.MessageDigest
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import okhttp3.OkHttpClient
import okhttp3.Request

/**
 * Fetches Global Free TV directory rows + stream URLs, then merges via [SupplementDedup]
 * (unique catalog rows + DaddyLive fallback mirrors).
 */
class GlobalFreeTvSource(
    httpClient: OkHttpClient,
) {
    private val fetchClient: OkHttpClient = httpClient.newBuilder()
        .dispatcher(
            okhttp3.Dispatcher().apply {
                maxRequests = GlobalFreeTvConfig.STREAM_FETCH_CONCURRENCY + 2
                maxRequestsPerHost = GlobalFreeTvConfig.STREAM_FETCH_CONCURRENCY
            },
        )
        .connectTimeout(GlobalFreeTvConfig.CONNECT_TIMEOUT_MS, TimeUnit.MILLISECONDS)
        .readTimeout(GlobalFreeTvConfig.READ_TIMEOUT_MS, TimeUnit.MILLISECONDS)
        .writeTimeout(GlobalFreeTvConfig.CONNECT_TIMEOUT_MS, TimeUnit.MILLISECONDS)
        .callTimeout(GlobalFreeTvConfig.CALL_TIMEOUT_MS, TimeUnit.MILLISECONDS)
        .retryOnConnectionFailure(false)
        .build()

    private val json = Json { ignoreUnknownKeys = true }

    data class FetchStats(
        val catalogRows: Int = 0,
        val streamsFetched: Int = 0,
        val streamsFailed: Int = 0,
        val entriesParsed: Int = 0,
        val entriesSkippedNonHttp: Int = 0,
        val channelsAfterDedup: Int = 0,
        val daddyFallbacksAttached: Int = 0,
        val catalogFetchOk: Boolean = false,
    )

    data class FetchOutcome(
        val channels: List<SupplementChannel>,
        val stats: FetchStats,
        val daddyFallbacks: Map<String, List<com.thothassistant.stepdaddy.gateway.model.SupplementFallbackMirror>> =
            emptyMap(),
    )

    private data class CatalogRow(
        val id: String,
        val name: String,
        val country: String?,
        val logo: String?,
        val likes: Int,
    )

    suspend fun fetchChannels(
        daddyChannels: List<Channel>,
        importMode: SupplementImportMode = SupplementImportMode.FULL_CATALOG,
    ): FetchOutcome = withContext(Dispatchers.IO) {
        val budget = GlobalFreeTvConfig.FETCH_BUDGET_MS
        val outcome = withTimeoutOrNull(budget) {
            fetchWithinBudget(daddyChannels, importMode)
        }
        if (outcome != null) return@withContext outcome
        Log.w(TAG, "Global Free TV fetch budget exceeded after ${budget}ms")
        FetchOutcome(emptyList(), FetchStats(catalogFetchOk = false))
    }

    private suspend fun fetchWithinBudget(
        daddyChannels: List<Channel>,
        importMode: SupplementImportMode,
    ): FetchOutcome = coroutineScope {
        ensureActive()
        val catalog = fetchCatalogCandidates()
        if (catalog.isEmpty()) {
            return@coroutineScope FetchOutcome(
                channels = emptyList(),
                stats = FetchStats(catalogFetchOk = false),
            )
        }

        val streamsFetched = AtomicInteger(0)
        val streamsFailed = AtomicInteger(0)
        val skippedNonHttp = AtomicInteger(0)
        val semaphore = Semaphore(GlobalFreeTvConfig.STREAM_FETCH_CONCURRENCY)
        val entries = catalog.map { row ->
            async {
                semaphore.withPermit {
                    ensureActive()
                    val urls = fetchStreamUrls(row.id)
                    if (urls == null) {
                        streamsFailed.incrementAndGet()
                        return@withPermit emptyList()
                    }
                    streamsFetched.incrementAndGet()
                    urls.mapNotNull { url ->
                        if (!GlobalFreeTvConfig.isPlayableHttpStream(url)) {
                            skippedNonHttp.incrementAndGet()
                            return@mapNotNull null
                        }
                        M3uParser.Entry(
                            name = row.name,
                            tvgId = row.id,
                            logo = row.logo,
                            groupTitle = null,
                            streamUrl = url,
                            sourcePlaylist = GlobalFreeTvConfig.PROVIDER_TAG +
                                ":" + row.country.orEmpty().ifBlank { "int" },
                        )
                    }
                }
            }
        }.awaitAll().flatten()

        val filtered = SupplementDedup.filterNewChannels(
            entries = entries,
            daddyChannels = daddyChannels,
            maxChannels = GlobalFreeTvConfig.MAX_CHANNELS_AFTER_DEDUP,
            importMode = importMode,
        ) { entry, _ ->
            toChannel(entry)
        }

        FetchOutcome(
            channels = filtered.channels,
            stats = FetchStats(
                catalogRows = catalog.size,
                streamsFetched = streamsFetched.get(),
                streamsFailed = streamsFailed.get(),
                entriesParsed = entries.size + skippedNonHttp.get(),
                entriesSkippedNonHttp = skippedNonHttp.get(),
                channelsAfterDedup = filtered.channels.size,
                daddyFallbacksAttached = filtered.daddyFallbacks.values.sumOf { it.size },
                catalogFetchOk = true,
            ),
            daddyFallbacks = filtered.daddyFallbacks,
        )
    }

    private fun fetchCatalogCandidates(): List<CatalogRow> {
        val out = ArrayList<CatalogRow>(GlobalFreeTvConfig.CANDIDATE_CHANNELS)
        var page = 1
        while (out.size < GlobalFreeTvConfig.CANDIDATE_CHANNELS) {
            val text = fetchText(GlobalFreeTvConfig.channelsUrl(page)) ?: break
            val rows = parseCatalogPage(text)
            if (rows.isEmpty()) break
            for (row in rows) {
                out += row
                if (out.size >= GlobalFreeTvConfig.CANDIDATE_CHANNELS) break
            }
            if (rows.size < GlobalFreeTvConfig.PAGE_SIZE) break
            page++
            if (page > 20) break
        }
        return out
    }

    private fun parseCatalogPage(text: String): List<CatalogRow> {
        val root = runCatching { json.parseToJsonElement(text).jsonObject }.getOrNull() ?: return emptyList()
        val data = root["data"]?.jsonArray ?: return emptyList()
        val out = ArrayList<CatalogRow>(data.size)
        for (element in data) {
            val row = element.jsonObject
            val hidden = row["is_hidden"]?.jsonPrimitive?.intOrNull
                ?: if (row["is_hidden"]?.jsonPrimitive?.booleanOrNull == true) 1 else 0
            if (hidden != 0) continue
            val nsfw = row["is_nsfw"]?.jsonPrimitive?.intOrNull
                ?: if (row["is_nsfw"]?.jsonPrimitive?.booleanOrNull == true) 1 else 0
            if (nsfw != 0) continue
            val id = row["id"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
            val name = row["name"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
            if (id.isEmpty() || name.isEmpty()) continue
            out += CatalogRow(
                id = id,
                name = name,
                country = row["country"]?.jsonPrimitive?.contentOrNull?.trim(),
                logo = row["logo"]?.jsonPrimitive?.contentOrNull?.trim()?.takeIf { it.isNotEmpty() },
                likes = row["likes"]?.jsonPrimitive?.intOrNull
                    ?: row["likes"]?.jsonPrimitive?.longOrNull?.toInt()
                    ?: 0,
            )
        }
        return out
    }

    private fun fetchStreamUrls(channelId: String): List<String>? {
        val text = fetchText(GlobalFreeTvConfig.streamsUrl(channelId)) ?: return null
        val root = runCatching { json.parseToJsonElement(text).jsonObject }.getOrNull() ?: return null
        val data = root["data"]?.jsonArray ?: return emptyList()
        return data.mapNotNull { element ->
            element.jsonObject["url"]?.jsonPrimitive?.contentOrNull?.trim()?.takeIf { it.isNotEmpty() }
        }
    }

    private fun fetchText(url: String): String? {
        val request = Request.Builder()
            .url(url)
            .header("User-Agent", SupplementConfig.USER_AGENT)
            .header("Accept", "application/json")
            .header("Referer", GlobalFreeTvConfig.REFERER)
            .get()
            .build()
        return runCatching {
            fetchClient.newCall(request).execute().use { response ->
                if (!response.isSuccessful) {
                    Log.d(TAG, "GFT fetch failed ${response.code} $url")
                    return@use null
                }
                val body = response.body ?: return@use null
                val bytes = body.bytes()
                if (bytes.isEmpty() || bytes.size > GlobalFreeTvConfig.MAX_BYTES_PER_RESPONSE) return@use null
                bytes.toString(Charsets.UTF_8)
            }
        }.getOrElse { exc ->
            Log.d(TAG, "GFT fetch error $url (${exc.message})")
            null
        }
    }

    private fun toChannel(entry: M3uParser.Entry): SupplementChannel {
        val countryHint = entry.sourcePlaylist
            ?.substringAfter(':', missingDelimiterValue = "")
            ?.takeIf { it.isNotBlank() }
        val countryTag = GlobalFreeTvConfig.countryTag(countryHint)
        val resolution = GroupTitleResolver.resolve(
            channelName = entry.name,
            tags = listOf(countryTag, "#gft"),
            channelId = null,
        )
        val id = "${GlobalFreeTvConfig.ID_PREFIX}${shortHash(entry.tvgId.orEmpty() + "|" + entry.streamUrl)}"
        return SupplementChannel(
            id = id,
            name = entry.name.trim(),
            tvgId = entry.tvgId?.trim()?.takeIf { it.isNotEmpty() },
            logo = entry.logo?.trim()?.takeIf { it.isNotEmpty() },
            groupTitle = resolution.groupTitle,
            streamUrl = entry.streamUrl.trim(),
            tags = listOf(countryTag, "#gft", "#live"),
            providerTag = GlobalFreeTvConfig.PROVIDER_TAG,
            referer = GlobalFreeTvConfig.REFERER,
            origin = GlobalFreeTvConfig.ORIGIN,
        )
    }

    private fun shortHash(value: String): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(value.toByteArray(Charsets.UTF_8))
        return digest.take(6).joinToString("") { "%02x".format(it) }
    }

    companion object {
        private const val TAG = "GlobalFreeTvSource"
    }
}
