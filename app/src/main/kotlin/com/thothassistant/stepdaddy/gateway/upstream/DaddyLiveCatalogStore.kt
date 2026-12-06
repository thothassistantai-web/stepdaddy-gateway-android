package com.thothassistant.stepdaddy.gateway.upstream

import android.content.Context
import com.thothassistant.stepdaddy.gateway.epg.EpgChannelMapper
import com.thothassistant.stepdaddy.gateway.epg.TvgIdResolver
import com.thothassistant.stepdaddy.gateway.model.Channel
import com.thothassistant.stepdaddy.gateway.model.UpstreamChannelRow
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject

/**
 * DaddyLive channel catalog I/O for [DaddyLiveClient]: SharedPreferences disk cache,
 * mirror `/api/channels` (or public directory) fetch, and row → [Channel] mapping.
 * Also owns the channelId → embed URL map learned from catalog rows.
 */
internal class DaddyLiveCatalogStore(
    context: Context,
    private val client: OkHttpClient,
    private val epgChannelMapper: EpgChannelMapper?,
    private val tvgIdResolver: TvgIdResolver?,
    private val logoResolver: LogoResolver?,
    private val channelMetaStore: ChannelMetaStore?,
) {
    private val prefs = context.getSharedPreferences("stepdaddy_channels", Context.MODE_PRIVATE)
    private val channelNameOverrides = ChannelNameOverrides(context)
    private val json = Json { ignoreUnknownKeys = true }
    private val embedUrls = mutableMapOf<String, String>()
    private val lock = Any()

    data class DiskCatalog(
        val channels: List<Channel>,
        val baseUrl: String?,
        val savedAtMs: Long,
    )

    fun embedUrlFor(channelId: String): String? = synchronized(lock) { embedUrls[channelId] }

    private fun rememberEmbed(channelId: String, url: String?) {
        if (url.isNullOrBlank()) return
        synchronized(lock) { embedUrls[channelId] = url }
    }

    fun loadDisk(): DiskCatalog? {
        val raw = prefs.getString(KEY_CHANNELS, null) ?: return null
        return try {
            val root = JSONObject(raw)
            val rows = root.getJSONArray("channels")
            val parsed = buildList {
                for (index in 0 until rows.length()) {
                    val row = rows.getJSONObject(index)
                    val id = row.optString("id")
                    val name = row.optString("name")
                    val tvgId = row.optString("tvg_id").takeIf { it.isNotBlank() }
                        ?: epgChannelMapper?.tvgIdFor(id, name)
                    val cachedLogo = row.optString("logo").takeIf { it.isNotBlank() }
                    val cachedEmbedUrl = row.optString("embed_url").takeIf { it.isNotBlank() }
                    if (id.isNotBlank() && name.isNotBlank()) {
                        rememberEmbed(id, cachedEmbedUrl)
                        add(channelFromRow(id, name, tvgId, cachedLogo, cachedEmbedUrl, fastPath = true))
                    }
                }
            }
            DiskCatalog(
                channels = parsed,
                baseUrl = root.optString("base_url").takeIf { it.isNotBlank() },
                savedAtMs = root.optLong("saved_at", 0L),
            )
        } catch (_: Exception) {
            null
        }
    }

    fun saveDisk(channels: List<Channel>, activeBaseUrl: String) {
        if (channels.isEmpty()) return
        val channelsArray = JSONArray()
        channels.forEach { channel ->
            val row = JSONObject()
                .put("id", channel.id)
                .put("name", channel.name)
                .put("tvg_id", channel.tvgId)
            channel.embedUrl?.takeIf { it.isNotBlank() }?.let { row.put("embed_url", it) }
            channel.logo?.takeIf { it.isNotBlank() }?.let { row.put("logo", it) }
            channelsArray.put(row)
        }
        val payload = JSONObject()
            .put("saved_at", System.currentTimeMillis())
            .put("base_url", activeBaseUrl)
            .put("channels", channelsArray)
        prefs.edit().putString(KEY_CHANNELS, payload.toString()).apply()
    }

    /** Rows from one mirror mapped to channels (empty when the mirror returned nothing usable). */
    suspend fun fetchChannels(baseUrl: String, isDaddyLiveMirror: Boolean): List<Channel> {
        val rows = fetchRows(baseUrl, isDaddyLiveMirror)
        return rows.mapNotNull { row ->
            val id = row.resolvedChannelId()
            if (id.isBlank() || row.channelName.isBlank()) return@mapNotNull null
            rememberEmbed(id, row.resolvedEmbedUrl())
            channelFromRow(id, row.channelName, cachedEmbedUrl = row.resolvedEmbedUrl(), fastPath = true)
        }.sortedWith(GroupTitleResolver.channelComparator())
    }

    suspend fun fetchRows(baseUrl: String, isDaddyLiveMirror: Boolean): List<UpstreamChannelRow> =
        withContext(Dispatchers.IO) {
            if (!isDaddyLiveMirror) return@withContext emptyList()
            val base = baseUrl.trimEnd('/')
            val request = Request.Builder()
                .url("$base/api/channels")
                .header("User-Agent", GatewayConfig.USER_AGENT)
                .header("Referer", "$base/")
                .get()
                .build()
            try {
                json.decodeFromString<List<UpstreamChannelRow>>(client.getText(request))
            } catch (exc: HttpStatusException) {
                if (exc.code != 404 && exc.code != 410) throw exc
                val directory = request.newBuilder().url("$base/24-7-channels.php").build()
                DaddyLiveCatalogParser.parse(client.getText(directory), baseUrl).also {
                    check(it.isNotEmpty()) { "Public channel directory contained no channel rows" }
                }
            }
        }

    private fun channelFromRow(
        channelId: String,
        channelName: String,
        cachedTvgId: String? = null,
        cachedLogo: String? = null,
        cachedEmbedUrl: String? = null,
        fastPath: Boolean = false,
    ): Channel {
        val id = channelId.trim()
        val upstreamName = channelName.trim().replace("#", "")
        val name = channelNameOverrides.nameFor(id, upstreamName)
        val tags = channelMetaStore?.tagsFor(upstreamName).orEmpty()
            .ifEmpty { channelMetaStore?.tagsFor(name).orEmpty() }
        val mappedId = epgChannelMapper?.tvgIdFor(id, upstreamName)
            ?: epgChannelMapper?.tvgIdFor(id, name)
        val tvgId = mappedId?.takeIf { it.isNotBlank() }
            ?: cachedTvgId?.takeIf { it.isNotBlank() }
            ?: if (fastPath) null else tvgIdResolver?.resolve(name, groupTitle = tags.firstOrNull())?.tvgId
        val logo = cachedLogo?.takeIf { logoResolver?.isPersistedRemoteLogo(it) == true }
        return Channel(
            id = id,
            name = name,
            tags = tags,
            tvgId = tvgId,
            logo = logo,
            embedUrl = cachedEmbedUrl?.takeIf { it.isNotBlank() },
        )
    }

    companion object {
        private const val KEY_CHANNELS = "channels_json"
    }
}
