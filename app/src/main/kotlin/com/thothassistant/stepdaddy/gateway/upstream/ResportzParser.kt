package com.thothassistant.stepdaddy.gateway.upstream

import android.util.Log
import com.thothassistant.stepdaddy.gateway.model.UpstreamManifest
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.ConnectionPool
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import org.json.JSONObject
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.net.URL
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import kotlin.math.min

class ResportzParser(
    private val client: OkHttpClient = defaultClient(),
    private val maxEmbedDepth: Int = DEFAULT_MAX_EMBED_DEPTH,
    private val mirrorLatencyTracker: MirrorLatencyTracker? = null,
    private val turnstileTicketProvider: TurnstileTicketProvider = UnavailableTurnstileTicketProvider,
    private val pageTicketClient: PageTicketClient = HttpPageTicketClient(client),
    private val playlistTokenClient: PlaylistTokenClient = HttpPlaylistTokenClient(client),
    /**
     * Invoked immediately before [TurnstileTicketProvider.obtain] so DaddyLiveClient can
     * release the global upstream hub slot (WebView waits must not pin `upstream_busy`).
     */
    private val beforeTurnstileObtain: suspend () -> Unit = {},
) {
    private val playlistTokens = TokenCache<PlaylistToken>()
    private val pageTickets = TokenCache<PageTicket>()
    /** dembed page tickets shared across edge channels (keyed by dembed origin), ~2 min. */
    private val sharedPageTickets = TokenCache<PageTicket>()
    private val playlistTokenLocks = ConcurrentHashMap<String, Mutex>()
    private val dlhdPathFailureCounts = ConcurrentHashMap<String, Int>()
    private val dlhdPathCooldownUntilMs = ConcurrentHashMap<String, Long>()
    private val dlhdHostFailureCounts = ConcurrentHashMap<String, Int>()
    private val dlhdHostCooldownUntilMs = ConcurrentHashMap<String, Long>()
    private val resportzHostFailureCounts = ConcurrentHashMap<String, Int>()
    private val resportzHostCooldownUntilMs = ConcurrentHashMap<String, Long>()
    private val winningEmbedByChannel = ConcurrentHashMap<String, CachedWinningEmbed>()

    suspend fun fetchManifest(
        channelId: String,
        refererBase: String,
        embedUrl: String? = null,
    ): UpstreamManifest {
        val referer = "${refererBase.trimEnd('/')}/"
        tryCachedWinningEmbed(channelId)?.let { return it }
        // The embed host can be offline while its last verified CDN still serves live HLS.
        // Treat this as a discovery seed, never as an unconditional or permanent route.
        if (runCatching { URL(refererBase).host }.getOrNull() == "dlive.sx") {
            CdnPlaylistAccess.bootstrap(channelId)?.let { (url, embedReferer) ->
                try {
                    val bootstrapTimeout = if (CdnPlaylistAccess.tokenEndpoint(url) != null) {
                        GatewayConfig.M3U8_FETCH_WITH_TURNSTILE_TIMEOUT_MS
                    } else {
                        4_500L
                    }
                    val direct = withTimeout(bootstrapTimeout) {
                        refreshFromMasterUrl(UpstreamManifest("", url, embedReferer))
                    }
                    check(direct.playlistText.startsWith("#EXTM3U")) { "CDN bootstrap returned non-HLS" }
                    Log.i(TAG, "Validated direct CDN binding channel=$channelId")
                    return direct
                } catch (exc: Exception) {
                    if (exc is CancellationException && exc !is TimeoutCancellationException) throw exc
                    Log.d(TAG, "CDN bootstrap unavailable channel=$channelId; using player discovery")
                }
            }
        }

        val candidates = watchUrlCandidates(channelId, refererBase, embedUrl)
        val liveCandidates = candidates.filter { DlhdEmbedUrl.isLiveStreamPageUrl(it) }
        val embedCandidates = candidates.filter { DlhdEmbedUrl.isEmbedPageUrl(it) }
        val dlhdCandidates = candidates.filter { isDlhdRelayUrl(it) && !DlhdEmbedUrl.isLiveStreamPageUrl(it) }
        val otherCandidates =
            candidates.filterNot {
                it in liveCandidates || it in embedCandidates || it in dlhdCandidates
            }

        var lastError: Exception? = null
        // Modern /live/stream={id} pages first (2026 DaddyLive hubs + _econfig).
        for (watchUrl in liveCandidates + embedCandidates) {
            try {
                val manifest = fetchManifestFromWatchPage(
                    channelId,
                    watchUrl,
                    refererForWatchUrl(watchUrl, referer),
                )
                markWatchHostSuccess(watchUrl)
                return manifest
            } catch (exc: Exception) {
                if (exc is CancellationException) throw exc
                lastError = exc
                markWatchHostFailure(watchUrl)
                Log.d(TAG, "watch failed $watchUrl: ${exc.message}")
            }
        }

        if (dlhdCandidates.isNotEmpty()) {
            val raced = raceDlhdWatchUrls(channelId, dlhdCandidates, referer)
            if (raced != null) {
                return raced
            }
        }

        for (watchUrl in otherCandidates) {
            try {
                val manifest = fetchManifestFromWatchPage(channelId, watchUrl, refererForWatchUrl(watchUrl, referer))
                markWatchHostSuccess(watchUrl)
                return manifest
            } catch (exc: Exception) {
                if (exc is CancellationException) throw exc
                lastError = exc
                markWatchHostFailure(watchUrl)
                Log.d(TAG, "watch failed $watchUrl: ${exc.message}")
            }
        }
        throw IllegalStateException(
            "resportz watch failed: ${lastError?.message ?: "no watch URLs"}",
            lastError,
        )
    }

    private suspend fun tryCachedWinningEmbed(channelId: String): UpstreamManifest? {
        val cached = winningEmbedByChannel[channelId] ?: return null
        val now = System.currentTimeMillis()
        if (now - cached.savedAtMs > GatewayConfig.WINNING_EMBED_CACHE_TTL_MS) {
            winningEmbedByChannel.remove(channelId, cached)
            return null
        }
        return runCatching {
            Log.d(TAG, "resportz winning-embed cache hit channel=$channelId url=${cached.embedUrl}")
            resolveFromEmbedPage(
                channelId = channelId,
                embedUrl = cached.embedUrl,
                referer = cached.referer.ifBlank { cached.embedUrl },
                iframePattern = "winning_embed_cache",
                depth = 0,
                attemptDeadlineMs = now + GatewayConfig.MIRROR_ATTEMPT_TIMEOUT_MS,
            )
        }.onFailure { exc ->
            if (exc is CancellationException) throw exc
            // 429 rate-limit: keep the binding — clearing it causes hub-walk stampedes mid-play.
            if (isHttpStatus(exc, 429)) {
                Log.d(TAG, "winning-embed 429 channel=$channelId — keeping cache url=${cached.embedUrl}")
            } else {
                winningEmbedByChannel.remove(channelId, cached)
                Log.d(TAG, "winning-embed cache miss channel=$channelId: ${exc.message}")
            }
        }.getOrNull()
    }

    /**
     * Cheap mid-play refresh: re-GET the already-resolved CDN m3u8 URL with the same referer.
     * Avoids tiestep/hub HTML and is what keeps MEDIA-SEQUENCE advancing under load.
     */
    suspend fun refreshFromMasterUrl(manifest: UpstreamManifest): UpstreamManifest {
        val referer = refererForMaster(manifest.refererHost, manifest.masterUrl)
        val (resolvedUrl, m3u8Text) = fetchM3u8TextReserved(manifest.masterUrl, referer)
        Log.d(TAG, "master-refresh ok (${m3u8Text.length} bytes) url=$resolvedUrl")
        return UpstreamManifest(
            playlistText = m3u8Text,
            masterUrl = resolvedUrl,
            refererHost = manifest.refererHost,
        )
    }

    private fun refererForMaster(refererHost: String, masterUrl: String): String {
        val host = refererHost.trim()
        return when {
            host.startsWith("http://") || host.startsWith("https://") ->
                if (host.endsWith("/")) host else "$host/"
            host.isNotEmpty() -> "https://${host.trimEnd('/')}/"
            else -> masterUrl
        }
    }

    private fun isHttpStatus(exc: Throwable, code: Int): Boolean {
        val status = exc as? HttpStatusException
        if (status != null) return status.code == code
        return exc.message?.contains("HTTP $code") == true
    }

    private suspend fun raceDlhdWatchUrls(
        channelId: String,
        candidates: List<String>,
        referer: String,
    ): UpstreamManifest? {
        val ordered = mirrorLatencyTracker?.orderedDlhdPaths(
            GatewayConfig.DLHD_PK_STREAM_PATHS.filter { path ->
                candidates.any { url -> url.contains("/$path/") }
            }.ifEmpty { GatewayConfig.DLHD_PK_STREAM_PATHS },
        ) ?: GatewayConfig.DLHD_PK_STREAM_PATHS
        val eligiblePaths = ordered.filterNot { isDlhdPathCoolingDown(it) }
        val activePaths = eligiblePaths.ifEmpty { ordered }

        val toRace = activePaths.mapNotNull { path ->
            candidates.firstOrNull { it.contains("/$path/") }
        }.distinct().take(GatewayConfig.DLHD_PK_PARALLEL_PROBE_COUNT)

        if (toRace.isEmpty()) return null
        if (toRace.size == 1) {
            val watchUrl = toRace.first()
            val path = dlhdPathFromUrl(watchUrl)
            val startedAt = System.nanoTime()
            return runCatching {
                val manifest = fetchManifestFromWatchPage(
                    channelId,
                    watchUrl,
                    refererForWatchUrl(watchUrl, referer),
                )
                val latencyMs = (System.nanoTime() - startedAt) / 1_000_000L
                        path?.let { mirrorLatencyTracker?.recordDlhdPathSuccess(it, latencyMs) }
                        path?.let { markDlhdPathSuccess(it) }
                        markWatchHostSuccess(watchUrl)
                manifest
            }.onFailure {
                path?.let { mirrorLatencyTracker?.recordDlhdPathFailure(it) }
                path?.let { markDlhdPathFailure(it) }
                        markWatchHostFailure(watchUrl)
            }.getOrNull()
        }

        return coroutineScope {
            val winner = CompletableDeferred<UpstreamManifest>()
            val jobs = toRace.map { watchUrl ->
                launch {
                    val path = dlhdPathFromUrl(watchUrl)
                    val startedAt = System.nanoTime()
                    try {
                        val manifest = fetchManifestFromWatchPage(
                            channelId,
                            watchUrl,
                            refererForWatchUrl(watchUrl, referer),
                        )
                        val latencyMs = (System.nanoTime() - startedAt) / 1_000_000L
                        path?.let { mirrorLatencyTracker?.recordDlhdPathSuccess(it, latencyMs) }
                        path?.let { markDlhdPathSuccess(it) }
                        markWatchHostSuccess(watchUrl)
                        if (!winner.isCompleted) {
                            winner.complete(manifest)
                        }
                    } catch (exc: CancellationException) {
                        throw exc
                    } catch (exc: Exception) {
                        path?.let { mirrorLatencyTracker?.recordDlhdPathFailure(it) }
                        path?.let { markDlhdPathFailure(it) }
                        markWatchHostFailure(watchUrl)
                        Log.d(TAG, "dlhd race failed $watchUrl: ${exc.message}")
                    }
                }
            }
            val result = withTimeoutOrNull(GatewayConfig.MIRROR_ATTEMPT_TIMEOUT_MS) {
                runCatching { winner.await() }.getOrNull()
            }
            jobs.forEach { it.cancel() }
            result
        }
    }

    private fun watchUrlCandidates(
        channelId: String,
        refererBase: String,
        embedUrl: String?,
    ): List<String> {
        val ordered = linkedSetOf<String>()
        // Prefer modern /live/stream={id} on the active mirror, then catalog embed URL.
        ordered += DlhdEmbedUrl.modernWatchUrlsForMirror(refererBase, channelId)
        embedUrl?.trim()?.takeIf { it.isNotEmpty() }?.let { ordered += it }
        ordered += DlhdEmbedUrl.buildRelayWatchUrls(channelId, orderedDlhdRelayHosts())
        for (host in orderedResportzHosts()) {
            val base = host.trimEnd('/')
            ordered += base + GatewayConfig.RESPORTZ_STREAM_PATH.format(channelId)
        }
        return ordered.toList()
    }

    private fun refererForWatchUrl(watchUrl: String, defaultReferer: String): String {
        if (DlhdEmbedUrl.isEmbedPageUrl(watchUrl) || DlhdEmbedUrl.isLiveStreamPageUrl(watchUrl)) {
            return watchUrl
        }
        return defaultReferer
    }

    private fun isDlhdRelayUrl(url: String): Boolean {
        if (DlhdEmbedUrl.isEmbedPageUrl(url) || DlhdEmbedUrl.isLiveStreamPageUrl(url)) return false
        val host = runCatching { URL(url).host.lowercase() }.getOrNull() ?: return false
        return dlhdRelayHosts().any { hostMatches(host, it) }
    }

    private fun dlhdPathFromUrl(url: String): String? =
        GatewayConfig.DLHD_PK_STREAM_PATHS.firstOrNull { path -> url.contains("/$path/") }

    private fun isDlhdPathCoolingDown(path: String): Boolean {
        val retryAt = dlhdPathCooldownUntilMs[path] ?: return false
        if (System.currentTimeMillis() >= retryAt) {
            dlhdPathCooldownUntilMs.remove(path)
            dlhdPathFailureCounts.remove(path)
            return false
        }
        return true
    }

    private fun markDlhdPathFailure(path: String) {
        val trimmed = path.trim()
        if (trimmed.isEmpty()) return
        val now = System.currentTimeMillis()
        val nextCount = (dlhdPathFailureCounts[trimmed] ?: 0) + 1
        dlhdPathFailureCounts[trimmed] = nextCount
        val backoff = min(
            GatewayConfig.DLHD_PATH_COOLDOWN_BASE_MS * (1L shl min(nextCount - 1, 4)),
            GatewayConfig.DLHD_PATH_COOLDOWN_MAX_MS,
        )
        dlhdPathCooldownUntilMs[trimmed] = now + backoff
    }

    private fun markDlhdPathSuccess(path: String) {
        val trimmed = path.trim()
        if (trimmed.isEmpty()) return
        dlhdPathFailureCounts.remove(trimmed)
        dlhdPathCooldownUntilMs.remove(trimmed)
    }

    private fun orderedDlhdRelayHosts(): List<String> {
        val hosts = GatewayConfig.DLHD_RELAY_HOSTS
        val eligible = hosts.filterNot { isDlhdHostCoolingDown(it) }
        return eligible.ifEmpty { hosts }
    }

    private fun orderedResportzHosts(): List<String> {
        val hosts = GatewayConfig.RESPORTZ_WATCH_HOSTS
        val eligible = hosts.filterNot { isResportzHostCoolingDown(it) }
        return eligible.ifEmpty { hosts }
    }

    private fun isDlhdHostCoolingDown(host: String): Boolean =
        isWatchHostCoolingDown(host, dlhdHostCooldownUntilMs, dlhdHostFailureCounts)

    private fun isResportzHostCoolingDown(host: String): Boolean =
        isWatchHostCoolingDown(host, resportzHostCooldownUntilMs, resportzHostFailureCounts)

    private fun isWatchHostCoolingDown(
        host: String,
        cooldowns: ConcurrentHashMap<String, Long>,
        failures: ConcurrentHashMap<String, Int>,
    ): Boolean {
        val key = hostKey(host)
        val retryAt = cooldowns[key] ?: return false
        if (System.currentTimeMillis() >= retryAt) {
            cooldowns.remove(key)
            failures.remove(key)
            return false
        }
        return true
    }

    private fun markWatchHostFailure(watchUrl: String) {
        val host = runCatching { URL(watchUrl).host.lowercase() }.getOrNull() ?: return
        when {
            isDlhdRelayHost(host) ->
                markHostFailure(
                    host,
                    dlhdHostFailureCounts,
                    dlhdHostCooldownUntilMs,
                    GatewayConfig.DLHD_HOST_COOLDOWN_BASE_MS,
                    GatewayConfig.DLHD_HOST_COOLDOWN_MAX_MS,
                )
            isResportzHost(host) ->
                markHostFailure(
                    host,
                    resportzHostFailureCounts,
                    resportzHostCooldownUntilMs,
                    GatewayConfig.RESPORTZ_HOST_COOLDOWN_BASE_MS,
                    GatewayConfig.RESPORTZ_HOST_COOLDOWN_MAX_MS,
                )
        }
    }

    private fun markWatchHostSuccess(watchUrl: String) {
        val host = runCatching { URL(watchUrl).host.lowercase() }.getOrNull() ?: return
        when {
            isDlhdRelayHost(host) -> {
                val key = hostKey(host)
                dlhdHostFailureCounts.remove(key)
                dlhdHostCooldownUntilMs.remove(key)
            }
            isResportzHost(host) -> {
                val key = hostKey(host)
                resportzHostFailureCounts.remove(key)
                resportzHostCooldownUntilMs.remove(key)
            }
        }
    }

    private fun markHostFailure(
        host: String,
        failures: ConcurrentHashMap<String, Int>,
        cooldowns: ConcurrentHashMap<String, Long>,
        baseMs: Long,
        maxMs: Long,
    ) {
        val key = hostKey(host)
        val now = System.currentTimeMillis()
        val nextCount = (failures[key] ?: 0) + 1
        failures[key] = nextCount
        val backoff = min(baseMs * (1L shl min(nextCount - 1, 4)), maxMs)
        cooldowns[key] = now + backoff
    }

    private fun hostKey(hostOrUrl: String): String =
        runCatching { URL(hostOrUrl).host.lowercase() }.getOrNull()
            ?: hostOrUrl.trim().lowercase()

    private fun isDlhdRelayHost(host: String): Boolean =
        dlhdRelayHosts().any { hostMatches(host, it) }

    private fun isResportzHost(host: String): Boolean =
        resportzHosts().any { hostMatches(host, it) }

    private fun dlhdRelayHosts(): Set<String> =
        GatewayConfig.DLHD_RELAY_HOSTS.mapNotNull { hostFromBase(it) }.toSet()

    private fun resportzHosts(): Set<String> =
        GatewayConfig.RESPORTZ_WATCH_HOSTS.mapNotNull { hostFromBase(it) }.toSet()

    private fun hostFromBase(baseUrl: String): String? =
        runCatching { URL(baseUrl).host.lowercase() }.getOrNull()

    private fun hostMatches(host: String, token: String): Boolean =
        host == token || host.endsWith(".$token")

    private suspend fun fetchManifestFromWatchPage(
        channelId: String,
        watchUrl: String,
        referer: String,
    ): UpstreamManifest {
        val attemptDeadlineMs =
            System.currentTimeMillis() + GatewayConfig.MIRROR_ATTEMPT_TIMEOUT_MS
        Log.d(TAG, "resportz watch $watchUrl")
        val watchHtml = getHtmlText(watchUrl, referer)
        Log.d(TAG, "resportz watch ok (${watchHtml.length} bytes)")
        TurnstileAttemptSignal.current()?.markMirrorResponded()

        // Direct m3u8 / _econfig on the watch page itself (modern hubs).
        ResportzHtmlParser.extractM3u8Url(watchHtml)?.let { match ->
            Log.d(TAG, "resportz watch m3u8 pattern=${match.pattern} url=${match.value}")
            val resolvedM3u8 = resolveM3u8Url(match.value, watchUrl)
            val (resolvedUrl, m3u8Text) = fetchM3u8TextReserved(resolvedM3u8, watchUrl)
            val manifest =
                UpstreamManifest(
                    playlistText = m3u8Text,
                    masterUrl = resolvedUrl,
                    refererHost = watchUrl,
                )
            rememberWinningEmbed(channelId, watchUrl, referer)
            return manifest
        }

        val hubUrls = ResportzHtmlParser.extractPlayerHubUrls(watchHtml, channelId, watchUrl)
        val iframeCandidates = ResportzHtmlParser.extractIframeCandidates(watchHtml, watchUrl)
        val orderedHubs =
            ResportzHtmlParser.prioritizeHubUrls(
                linkedSetOf<String>().apply {
                    hubUrls.forEach { add(it) }
                    iframeCandidates.forEach { add(it.value) }
                },
            )

        if (orderedHubs.isEmpty()) {
            val rawIframe = ResportzHtmlParser.firstRawIframeSrc(watchHtml, watchUrl)
            if (rawIframe != null && ResportzHtmlParser.isEmbedStub(rawIframe)) {
                error("embed stub host for channel $channelId ($rawIframe)")
            }
            error("Failed to find player hub/iframe for channel $channelId")
        }
        var lastError: Exception? = null
        for (hubUrl in orderedHubs) {
            val remaining = attemptDeadlineMs - System.currentTimeMillis()
            if (remaining <= 400L) {
                break
            }
            if (
                ResportzHtmlParser.isDeprioritizedHub(hubUrl) &&
                remaining < GatewayConfig.DEPRIORITIZED_HUB_MIN_REMAINING_MS
            ) {
                Log.d(
                    TAG,
                    "skip deprioritized hub remaining=${remaining}ms url=$hubUrl",
                )
                continue
            }
            val pattern =
                iframeCandidates.firstOrNull { it.value == hubUrl }?.pattern
                    ?: if (hubUrl.contains("nontongo", ignoreCase = true)) {
                        "nontongo_hub"
                    } else {
                        "player_hub"
                    }
            Log.d(TAG, "resportz hub pattern=$pattern url=$hubUrl")
            try {
                return resolveFromEmbedPage(
                    channelId = channelId,
                    embedUrl = hubUrl,
                    referer = watchUrl,
                    iframePattern = pattern,
                    depth = 0,
                    attemptDeadlineMs = attemptDeadlineMs,
                )
            } catch (exc: Exception) {
                if (exc is CancellationException && exc !is TimeoutCancellationException) {
                    throw exc
                }
                lastError = exc
                Log.d(TAG, "hub failed pattern=$pattern: ${exc.message}")
                if (isFailFast403(exc, hubUrl)) {
                    Log.d(TAG, "fail-fast 403 hub url=$hubUrl")
                }
            }
        }
        throw lastError ?: error("Failed to resolve m3u8 for channel $channelId")
    }

    private suspend fun resolveFromEmbedPage(
        channelId: String,
        embedUrl: String,
        referer: String,
        iframePattern: String,
        depth: Int,
        attemptDeadlineMs: Long,
    ): UpstreamManifest {
        if (ResportzHtmlParser.isEmbedStub(embedUrl)) {
            error("embed stub host for channel $channelId ($embedUrl)")
        }
        val sourcePageHtml = getHtmlText(embedUrl, referer)
        Log.d(TAG, "resportz embed ok pattern=$iframePattern (${sourcePageHtml.length} bytes)")
        val m3u8Match = ResportzHtmlParser.extractM3u8Url(sourcePageHtml)
        if (m3u8Match != null) {
            Log.d(TAG, "resportz m3u8 pattern=${m3u8Match.pattern} url=${m3u8Match.value}")
            val resolvedM3u8 = resolveM3u8Url(m3u8Match.value, embedUrl)
            val (resolvedUrl, m3u8Text) = fetchM3u8TextReserved(resolvedM3u8, embedUrl)
            Log.d(TAG, "resportz m3u8 ok (${m3u8Text.length} bytes)")
            val manifest =
                UpstreamManifest(
                    playlistText = m3u8Text,
                    masterUrl = resolvedUrl,
                    // Keep the full embed URL so referer-sensitive hosts (xameleon) pass validation.
                    refererHost = embedUrl,
                )
            rememberWinningEmbed(channelId, embedUrl, referer)
            return manifest
        }
        if (depth + 1 >= maxEmbedDepth) {
            error("Failed to find encoded m3u8 source for channel $channelId")
        }
        val nestedHubs =
            ResportzHtmlParser.prioritizeHubUrls(
                linkedSetOf<String>().apply {
                    ResportzHtmlParser.extractPlayerHubUrls(sourcePageHtml, channelId, embedUrl)
                        .forEach { add(it) }
                    ResportzHtmlParser.extractIframeCandidates(sourcePageHtml, embedUrl)
                        .forEach { add(it.value) }
                },
            )
        if (nestedHubs.isEmpty()) {
            error("Failed to find encoded m3u8 source for channel $channelId")
        }
        var nestedError: Exception? = null
        for (childUrl in nestedHubs) {
            val remaining = attemptDeadlineMs - System.currentTimeMillis()
            if (remaining <= 400L) {
                break
            }
            if (
                ResportzHtmlParser.isDeprioritizedHub(childUrl) &&
                remaining < GatewayConfig.DEPRIORITIZED_HUB_MIN_REMAINING_MS
            ) {
                Log.d(TAG, "skip nested deprioritized hub remaining=${remaining}ms url=$childUrl")
                continue
            }
            Log.d(TAG, "resportz nested hub depth=${depth + 1} url=$childUrl")
            try {
                return resolveFromEmbedPage(
                    channelId = channelId,
                    embedUrl = childUrl,
                    referer = embedUrl,
                    iframePattern = "nested_hub",
                    depth = depth + 1,
                    attemptDeadlineMs = attemptDeadlineMs,
                )
            } catch (exc: Exception) {
                if (exc is CancellationException && exc !is TimeoutCancellationException) {
                    throw exc
                }
                nestedError = exc
                if (isFailFast403(exc, childUrl)) {
                    Log.d(TAG, "fail-fast 403 nested hub url=$childUrl")
                }
            }
        }
        throw nestedError ?: error("Failed to find encoded m3u8 source for channel $channelId")
    }

    private fun rememberWinningEmbed(channelId: String, embedUrl: String, referer: String) {
        val trimmed = channelId.trim()
        if (trimmed.isEmpty() || embedUrl.isBlank()) return
        winningEmbedByChannel[trimmed] =
            CachedWinningEmbed(
                embedUrl = embedUrl,
                referer = referer,
                savedAtMs = System.currentTimeMillis(),
            )
    }

    fun clearWinningEmbed(channelId: String) {
        val trimmed = channelId.trim()
        if (trimmed.isEmpty()) return
        winningEmbedByChannel.remove(trimmed)
    }

    fun clearAllWinningEmbeds() {
        winningEmbedByChannel.clear()
    }

    /**
     * Drop cached playlist-tokens / page-tickets so the next edge fetch re-runs
     * dembed Turnstile → redeem → playlist-token. Used by TOKEN_403 healing.
     */
    fun clearAuthCaches(reason: String = "heal") {
        playlistTokens.clear()
        pageTickets.clear()
        sharedPageTickets.clear()
        Log.i(TAG, "cleared playlist-token/page-ticket caches ($reason)")
    }

    private fun isFailFast403(exc: Exception, hubUrl: String): Boolean {
        if (!ResportzHtmlParser.isFailFast403Hub(hubUrl)) return false
        val status = exc as? HttpStatusException
        if (status != null) return status.code == 403
        return exc.message?.contains("HTTP 403") == true
    }

    private fun resolveM3u8Url(m3u8Url: String, baseUrl: String): String {
        val cleaned = EconfigDecoder.normalizeStreamUrl(m3u8Url)
        return if (cleaned.startsWith("http://") || cleaned.startsWith("https://")) {
            cleaned
        } else {
            ResportzHtmlParser.resolveUrl(baseUrl, cleaned)
        }
    }

    private suspend fun fetchM3u8TextReserved(m3u8Url: String, referer: String): Pair<String, String> {
        // Hub walk may have burned the outer mirror withTimeout; keep m3u8 fetch alive.
        // Tokenized edge playlists need Turnstile WebView time — do not use the 3.5s budget.
        val needsTurnstile =
            CdnPlaylistAccess.tokenEndpoint(m3u8Url) != null ||
                m3u8Url.toHttpUrlOrNull()?.host?.startsWith("edge.") == true
        val fetchTimeoutMs = if (needsTurnstile) {
            GatewayConfig.M3U8_FETCH_WITH_TURNSTILE_TIMEOUT_MS
        } else {
            GatewayConfig.M3U8_FETCH_TIMEOUT_MS
        }
        Log.d(TAG, "m3u8_reserved timeoutMs=$fetchTimeoutMs turnstile=$needsTurnstile")
        val signal = TurnstileAttemptSignal.current()
        signal?.markM3u8Reserved()
        return try {
            withContext(NonCancellable) {
                withTimeout(fetchTimeoutMs) {
                    fetchM3u8Text(m3u8Url, referer)
                }
            }
        } catch (exc: TimeoutCancellationException) {
            if (signal?.handshakeStarted == true) {
                signal.markFailed("turnstile_timeout")
                throw TurnstileHandshakeException("turnstile_timeout")
            }
            throw exc
        }
    }

    private suspend fun fetchM3u8Text(m3u8Url: String, referer: String): Pair<String, String> {
        val candidates = linkedSetOf(m3u8Url)
        if (m3u8Url.contains("index.m3u8")) {
            candidates += m3u8Url.replace("index.m3u8", "tracks-v1a1/mono.m3u8")
            candidates += m3u8Url.replace("index.m3u8", "mono.m3u8")
        }
        var lastError: Exception? = null
        for (candidate in candidates) {
            try {
                return candidate to getText(candidate, referer)
            } catch (exc: TurnstileHandshakeException) {
                // Alternate rendition URLs hit the same dembed gate — never re-solve per candidate.
                throw exc
            } catch (exc: Exception) {
                lastError = exc
                Log.d(TAG, "m3u8 fetch failed for $candidate: ${exc.message}")
            }
        }
        throw lastError ?: error("Failed to fetch m3u8")
    }

    private suspend fun getHtmlText(url: String, referer: String): String =
        withTimeout(GatewayConfig.HUB_PAGE_TIMEOUT_MS) {
            getText(url, referer)
        }

    private suspend fun getText(url: String, referer: String): String {
        fun request(target: String): Request {
            val builder = Request.Builder().url(target)
                .header("User-Agent", GatewayConfig.USER_AGENT).header("Referer", referer)
            CdnPlaylistAccess.origin(referer)?.let { builder.header("Origin", it) }
            return builder.get().build()
        }
        val endpoint = CdnPlaylistAccess.tokenEndpoint(url)
        if (endpoint == null) return client.getText(request(url))
        val cacheKey = "$endpoint|${CdnPlaylistAccess.origin(referer)}"
        val slug = endpoint.queryParameter("slug") ?: throw TurnstileHandshakeException("playlist_slug_missing")
        suspend fun token(force: Boolean): PlaylistToken = playlistTokenLocks.getOrPut(cacheKey) { Mutex() }.withLock {
            val cached = playlistTokens.get(cacheKey)
            if (!force && cached?.isUsable() == true) {
                cached
            } else {
                val response = try {
                    JSONObject(client.getText(request(endpoint.toString())))
                } catch (exc: HttpStatusException) {
                    if (exc.code != 403) throw exc
                    return@withLock obtainAuthorizedPlaylistToken(
                        endpoint.host,
                        slug,
                        referer,
                        cacheKey,
                        force = true,
                    )
                }
                val value = response.optString("token").ifBlank { response.optString("playlist_token") }
                check(value.isNotBlank()) { "Playlist token was empty" }
                val ttlMs = (response.optLong("ttl", 120L) * 500L).coerceIn(10_000L, 1_800_000L)
                PlaylistToken(value, System.currentTimeMillis() + ttlMs).also {
                    playlistTokens.put(cacheKey, it, ttlMs)
                }
            }
        }
        suspend fun readAuthorized(token: PlaylistToken): String = try {
            client.getText(request(StreamResolver.applyToken(url, token)))
        } catch (exc: HttpStatusException) {
            // Keep short-lived credentials out of resolver failure logs.
            throw HttpStatusException(exc.code, url.toHttpUrl(), exc.responseMessage)
        }
        return try {
            try {
                readAuthorized(token(false))
            } catch (exc: HttpStatusException) {
                if (exc.code != 403) throw exc
                playlistTokens.invalidate(cacheKey)
                pageTickets.invalidate("page|$cacheKey")
                readAuthorized(token(true))
            }
        } catch (exc: TurnstileHandshakeException) {
            TurnstileAttemptSignal.current()?.markFailed(exc.message ?: "turnstile_failed")
            throw exc
        }
    }

    /**
     * dembed Turnstile → page-ticket redeem → edge playlist-token.
     * Failures stay scoped to [cacheKey] and do not mark dlhd mirrors dead.
     */
    private suspend fun obtainAuthorizedPlaylistToken(
        edgeHost: String,
        slug: String,
        referer: String,
        cacheKey: String,
        force: Boolean,
    ): PlaylistToken {
        val signal = TurnstileAttemptSignal.current()
        signal?.failureReason?.let { reason ->
            // This attempt already failed the handshake — do not solve again on another watch URL.
            throw TurnstileHandshakeException(reason)
        }
        // The mirror already answered; from here on (bootstrap, solver queue, redeem, token)
        // the time belongs to the dembed gate and must never be booked as a mirror timeout.
        signal?.markStarted()
        val bootstrapHtml = client.getText(
            Request.Builder().url(referer)
                .header("User-Agent", GatewayConfig.USER_AGENT)
                .header("Referer", referer)
                .build(),
        )
        val challenge = DembedChallengeParser.parse(bootstrapHtml)
            ?: throw TurnstileHandshakeException("dembed_challenge_missing")
        Log.i(TAG, "turnstile_sitekey_verified=${challenge.siteKey == DembedBootstrapSitekeyExtractor.VERIFIED_DEMBED_SITE_KEY} channel=$slug")
        val pageTicketKey = "page|$cacheKey"
        val sharedKey = sharedTicketKey(referer)
        val cachedPage = if (!force) {
            pageTickets.get(pageTicketKey)?.takeIf { it.isUsable() }
        } else {
            null
        }
        val sharedPage = if (cachedPage == null) {
            sharedPageTickets.get(sharedKey)?.takeIf { it.isUsable() }
        } else {
            null
        }
        val edgeBase = challenge.edgeBase.ifBlank { "https://$edgeHost" }
        if (sharedPage != null) {
            try {
                val exchanged = playlistTokenClient.exchange(edgeBase, slug, sharedPage, referer)
                playlistTokens.put(cacheKey, exchanged, exchanged.expiresAtMs - System.currentTimeMillis())
                Log.i(TAG, "shared_page_ticket_reused channel=$slug")
                return exchanged
            } catch (exc: TurnstileHandshakeException) {
                // Ticket is bound to another channel's challenge — solve fresh once.
                sharedPageTickets.invalidate(sharedKey)
                Log.d(TAG, "shared_page_ticket_rejected channel=$slug: ${exc.message}")
            }
        }
        val pageTicket: PageTicket = cachedPage ?: obtainFreshPageTicket(
            challenge = challenge,
            referer = referer,
            slug = slug,
            pageTicketKey = pageTicketKey,
        )
        val exchanged = playlistTokenClient.exchange(edgeBase, slug, pageTicket, referer)
        playlistTokens.put(cacheKey, exchanged, exchanged.expiresAtMs - System.currentTimeMillis())
        Log.d(TAG, "playlist_token_exchanged channel=$slug ttlMs=${exchanged.expiresAtMs - System.currentTimeMillis()}")
        return exchanged
    }

    /**
     * dembed Turnstile obtain + redeem. Releases the hub upstream slot via
     * [beforeTurnstileObtain] first, then takes the dedicated Turnstile limiter.
     */
    private suspend fun obtainFreshPageTicket(
        challenge: DembedChallenge,
        referer: String,
        slug: String,
        pageTicketKey: String,
    ): PageTicket {
        // Release hub/CDN semaphore before WebView — token obtain is owned by the
        // Turnstile agent path; healer owns not blocking TiviMate on that wait.
        if (TurnstileAttemptSignal.current()?.allowSolve == false) {
            throw TurnstileHandshakeException(BackgroundResolve.DEFERRED_REASON)
        }
        beforeTurnstileObtain()
        val turnstileLim =
            com.thothassistant.stepdaddy.gateway.diagnostics.RuntimeTuneRuntime.turnstileLimiter
        val gotTurnstileSlot = turnstileLim.tryAcquire(
            limit = { GatewayConfig.TURNSTILE_MAX_CONCURRENT },
            waitMs = GatewayConfig.TURNSTILE_ACQUIRE_WAIT_MS,
        )
        if (!gotTurnstileSlot) {
            throw TurnstileHandshakeException("turnstile_busy")
        }
        try {
            TurnstileAttemptSignal.current()?.markStarted()
            // Preferred: solve + redeem inside the solving browser context (its own cookies/UA).
            turnstileTicketProvider.obtainPageTicket(challenge, referer)?.let { inPage ->
                pageTickets.put(pageTicketKey, inPage, inPage.expiresAtMs - System.currentTimeMillis())
                sharedPageTickets.put(
                    sharedTicketKey(referer),
                    inPage,
                    minOf(GatewayConfig.SHARED_PAGE_TICKET_TTL_MS, inPage.expiresAtMs - System.currentTimeMillis()),
                )
                Log.i(TAG, "dembed_page_ticket_redeemed_in_page channel=$slug cookies=${inPage.cookies.size}")
                return inPage
            }
            val cfToken = turnstileTicketProvider.obtain(challenge.siteKey, referer)
            Log.d(
                TAG,
                "turnstile_ticket_obtained channel=$slug " +
                    "uaSet=${!cfToken.userAgent.isNullOrBlank()} cookies=${cfToken.cookies.size}",
            )
            val ticket = try {
                // OkHttp callTimeout is 35s; don't hold the Turnstile slot that long on a hung redeem.
                withTimeout(GatewayConfig.PAGE_TICKET_REDEEM_TIMEOUT_MS) {
                    pageTicketClient.redeem(referer, challenge, cfToken)
                }
            } catch (exc: Exception) {
                Log.w(TAG, "dembed_page_ticket_redeem_failed channel=$slug err=${exc.message}")
                throw exc
            }
            pageTickets.put(pageTicketKey, ticket, ticket.expiresAtMs - System.currentTimeMillis())
            sharedPageTickets.put(
                sharedTicketKey(referer),
                ticket,
                minOf(GatewayConfig.SHARED_PAGE_TICKET_TTL_MS, ticket.expiresAtMs - System.currentTimeMillis()),
            )
            Log.d(
                TAG,
                "dembed_page_ticket_redeemed channel=$slug " +
                    "ttlMs=${ticket.expiresAtMs - System.currentTimeMillis()}",
            )
            return ticket
        } finally {
            turnstileLim.release()
        }
    }

    private fun sharedTicketKey(referer: String): String =
        "shared|${CdnPlaylistAccess.origin(referer) ?: referer.substringBefore('?')}"

    private data class CachedWinningEmbed(
        val embedUrl: String,
        val referer: String,
        val savedAtMs: Long,
    )

    companion object {
        private const val TAG = "ResportzParser"

        /** Enough depth for nontongo → dlive → assetrage `_econfig` (and similar chains). */
        const val DEFAULT_MAX_EMBED_DEPTH: Int = 8

        fun defaultClient(): OkHttpClient =
            OkHttpClient.Builder()
                .connectionPool(ConnectionPool(8, 5, TimeUnit.MINUTES))
                .followRedirects(true)
                .followSslRedirects(true)
                .connectTimeout(GatewayConfig.UPSTREAM_CONNECT_TIMEOUT_SEC, TimeUnit.SECONDS)
                .readTimeout(GatewayConfig.UPSTREAM_READ_TIMEOUT_SEC, TimeUnit.SECONDS)
                .writeTimeout(GatewayConfig.UPSTREAM_WRITE_TIMEOUT_SEC, TimeUnit.SECONDS)
                .callTimeout(GatewayConfig.UPSTREAM_CALL_TIMEOUT_SEC, TimeUnit.SECONDS)
                .build()
    }
}
