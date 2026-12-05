package com.thothassistant.stepdaddy.gateway.routes

import com.thothassistant.stepdaddy.gateway.GatewayEnvironment
import com.thothassistant.stepdaddy.gateway.diagnostics.RuntimeTuneRuntime
import com.thothassistant.stepdaddy.gateway.diagnostics.StreamDiagnostics
import com.thothassistant.stepdaddy.gateway.upstream.BodyTooLargeException
import com.thothassistant.stepdaddy.gateway.upstream.ContentCrypto
import com.thothassistant.stepdaddy.gateway.upstream.DaddyLiveClient
import com.thothassistant.stepdaddy.gateway.upstream.GatewayConfig
import com.thothassistant.stepdaddy.gateway.upstream.HlsImageSegmentUnwrapper
import com.thothassistant.stepdaddy.gateway.upstream.HttpStatusException
import com.thothassistant.stepdaddy.gateway.upstream.M3u8Rewriter
import com.thothassistant.stepdaddy.gateway.upstream.SegmentFormat
import com.thothassistant.stepdaddy.gateway.upstream.readLimited
import com.thothassistant.stepdaddy.gateway.upstream.segmentFormat
import com.thothassistant.stepdaddy.gateway.upstream.useAsyncResponse
import com.thothassistant.stepdaddy.gateway.upstream.getText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
import io.ktor.server.response.header
import io.ktor.server.response.respond
import io.ktor.server.response.respondBytes
import io.ktor.server.response.respondText
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.IOException
import java.io.InterruptedIOException
import java.net.URL
import java.util.concurrent.TimeUnit
import kotlin.math.min

class ContentRoutes(
    private val environment: GatewayEnvironment,
    private val client: DaddyLiveClient,
    private val httpClient: OkHttpClient,
) {
    private val dlhdHostFailureCounts = mutableMapOf<String, Int>()
    private val dlhdHostCooldownUntilMs = mutableMapOf<String, Long>()
    private val dlhdHostLock = Any()
    private val binaryProxySlots = RuntimeTuneRuntime.contentProxyLimiter
    private val binaryHttpClient = httpClient.newBuilder()
        .callTimeout(GatewayConfig.CONTENT_PROXY_SEGMENT_TIMEOUT_MS, TimeUnit.MILLISECONDS)
        .build()
    private val refreshLock = Any()
    private var lastCacheRefreshNanos: Long? = null

    suspend fun content(call: ApplicationCall, encryptedPath: String) {
        val upstreamUrl = runCatching { ContentCrypto.decrypt(encryptedPath) }
            .getOrElse {
                call.respond(HttpStatusCode.BadRequest, mapOf("error" to "invalid_path"))
                return
            }
        try {
            if (isM3u8Url(upstreamUrl)) {
                serveProxiedPlaylist(call, upstreamUrl)
            } else {
                serveBinary(call, upstreamUrl, referer = upstreamUrl)
            }
        } catch (exc: CancellationException) {
            throw exc
        } catch (exc: Exception) {
            respondContentProxyError(call, exc, fallback = "content_proxy_error")
        }
    }

    suspend fun vodContent(call: ApplicationCall, encryptedUrl: String, encryptedReferer: String) {
        val upstreamUrl = runCatching { ContentCrypto.decrypt(encryptedUrl) }
            .getOrElse {
                call.respond(HttpStatusCode.BadRequest, mapOf("error" to "invalid_vod_url"))
                return
            }
        val embedReferer = runCatching { ContentCrypto.decrypt(encryptedReferer) }
            .getOrElse {
                call.respond(HttpStatusCode.BadRequest, mapOf("error" to "invalid_vod_referer"))
                return
            }
        try {
            if (isM3u8Url(upstreamUrl)) {
                serveProxiedVodPlaylist(call, upstreamUrl, embedReferer)
            } else {
                serveBinary(call, upstreamUrl, referer = embedReferer)
            }
        } catch (exc: CancellationException) {
            throw exc
        } catch (exc: Exception) {
            respondContentProxyError(call, exc, fallback = "vod_content_proxy_error", refreshLive = false)
        }
    }

    private suspend fun respondContentProxyError(
        call: ApplicationCall,
        exc: Exception,
        fallback: String,
        refreshLive: Boolean = true,
    ) {
        val upstreamError = exc as? HttpStatusException
        val upstreamStatus = upstreamError?.code
        // A batch of expired live segments should trigger one refresh, not clear every
        // channel's cache for every failed segment. Outages/timeouts don't imply a stale URL.
        if (refreshLive && upstreamStatus in setOf(403, 404, 410) && claimCacheRefresh()) {
            client.invalidateFreshStreamCaches()
        }
        if (call.response.isCommitted) throw exc
        val timedOut = exc is InterruptedIOException
        val retriable = when (exc) {
            is BodyTooLargeException -> false
            is HttpStatusException -> upstreamStatus in setOf(403, 404, 408, 410, 425, 429, 500, 502, 503, 504)
            is IOException -> true
            else -> false
        }
        if (retriable) {
            val retryAfter = upstreamError?.retryAfter?.trim()?.toLongOrNull()?.coerceAtLeast(1) ?: 1L
            call.response.header(HttpHeaders.RetryAfter, retryAfter.toString())
        }
        call.respond(
            when {
                timedOut -> HttpStatusCode.GatewayTimeout
                retriable -> HttpStatusCode.ServiceUnavailable
                else -> HttpStatusCode.BadGateway
            },
            mapOf("error" to if (timedOut) "content_proxy_segment_timeout" else fallback, "transient" to retriable),
        )
    }

    private fun claimCacheRefresh(): Boolean = synchronized(refreshLock) {
        val now = System.nanoTime()
        val last = lastCacheRefreshNanos
        if (last != null && now - last < TimeUnit.SECONDS.toNanos(5)) {
            false
        } else {
            lastCacheRefreshNanos = now
            true
        }
    }

    suspend fun key(call: ApplicationCall, encryptedUrl: String, encryptedHost: String) {
        val upstreamUrl = runCatching { ContentCrypto.decrypt(encryptedUrl) }
            .getOrElse {
                call.respond(HttpStatusCode.BadRequest, mapOf("error" to "invalid_key_url"))
                return
            }
        val refererHost = runCatching { ContentCrypto.decrypt(encryptedHost) }
            .getOrElse {
                call.respond(HttpStatusCode.BadRequest, mapOf("error" to "invalid_key_host"))
                return
            }
        try {
            val referer = if (refererHost.startsWith("http")) refererHost else "https://$refererHost/"
            val request = Request.Builder()
                .url(upstreamUrl)
                .header("User-Agent", GatewayConfig.USER_AGENT)
                .header("Referer", referer)
                .get()
                .build()
            val bytes = withContext(Dispatchers.IO) {
                binaryHttpClient.newCall(request).useAsyncResponse { response ->
                    if (!response.isSuccessful) {
                        throw HttpStatusException(
                            code = response.code,
                            url = response.request.url,
                            responseMessage = response.message,
                            retryAfter = response.header(HttpHeaders.RetryAfter),
                        )
                    }
                    response.body?.readLimited(response.request.url, 64L * 1024) ?: byteArrayOf()
                }
            }
            call.response.header(HttpHeaders.AccessControlAllowOrigin, "*")
            call.respondBytes(bytes, ContentType.Application.OctetStream)
        } catch (exc: CancellationException) {
            throw exc
        } catch (exc: Exception) {
            respondContentProxyError(call, exc, fallback = "key_proxy_error", refreshLive = false)
        }
    }

    private suspend fun serveProxiedPlaylist(call: ApplicationCall, upstreamUrl: String) {
        val parsed = URL(upstreamUrl)
        val candidates = buildPlaylistCandidates(upstreamUrl, parsed)
        var playlistText: String? = null
        var lastError: Exception? = null
        var resolvedUrl: String? = null
        var resolvedHost: String? = null
        for (candidate in candidates) {
            try {
                val request = Request.Builder()
                    .url(candidate.url)
                    .header("User-Agent", GatewayConfig.USER_AGENT)
                    .header("Referer", candidate.referer)
                    .header("Accept-Encoding", "identity")
                    .get()
                    .build()
                playlistText = withContext(Dispatchers.IO) {
                    httpClient.getText(request)
                }
                resolvedUrl = candidate.url
                resolvedHost = runCatching { URL(candidate.url).host }.getOrNull()
                candidate.cooldownKey?.let { markDlhdHostSuccess(it) }
                break
            } catch (exc: CancellationException) {
                throw exc
            } catch (exc: Exception) {
                // An explicit provider backoff is not a signal to keep retrying this playlist.
                if (exc is HttpStatusException && (exc.code == 429 || exc.retryAfter != null)) throw exc
                lastError = exc
                candidate.cooldownKey?.let { markDlhdHostFailure(it) }
            }
        }
        if (playlistText == null) {
            throw lastError ?: IllegalStateException("upstream playlist unavailable")
        }
        val rewriteUrl = resolvedUrl ?: upstreamUrl
        val segmentReferer = resolvedHost?.takeIf { isDlhdHost(it) }?.let { "https://${it.trimEnd('/')}/" }
        val rewritten = M3u8Rewriter.rewrite(
            m3u8Text = playlistText,
            m3u8Url = rewriteUrl,
            refererHost = resolvedHost ?: parsed.host,
            useProxy = true,
            apiUrl = environment.loopbackBase(),
            preferLighterVariant = false,
            segmentReferer = segmentReferer,
        )
        call.response.header(HttpHeaders.AccessControlAllowOrigin, "*")
        call.response.header(HttpHeaders.CacheControl, "no-cache")
        call.respondText(rewritten, ContentType("application", "vnd.apple.mpegurl"))
    }

    private suspend fun serveProxiedVodPlaylist(
        call: ApplicationCall,
        upstreamUrl: String,
        embedReferer: String,
    ) {
        val request = Request.Builder()
            .url(upstreamUrl)
            .header("User-Agent", GatewayConfig.USER_AGENT)
            .header("Referer", embedReferer)
            .header("Accept-Encoding", "identity")
            .get()
            .build()
        val playlistText = withContext(Dispatchers.IO) {
            httpClient.getText(request)
        }
        val rewritten = M3u8Rewriter.rewrite(
            m3u8Text = playlistText,
            m3u8Url = upstreamUrl,
            refererHost = embedReferer,
            useProxy = true,
            apiUrl = environment.loopbackBase(),
            // Prefer lighter variants on sticks — large TS segments download slower than #EXTINF
            // and cause ExoPlayer underruns that look like looping every few seconds.
            preferLighterVariant = true,
            segmentReferer = embedReferer,
        )
        call.response.header(HttpHeaders.AccessControlAllowOrigin, "*")
        call.response.header(HttpHeaders.CacheControl, "no-cache")
        call.respondText(rewritten, ContentType("application", "vnd.apple.mpegurl"))
    }

    private suspend fun serveBinary(call: ApplicationCall, upstreamUrl: String, referer: String) {
        val t0 = System.nanoTime()
        fun elapsedMs() = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - t0)
        val outcome = binaryProxySlots.withSlot(
            limit = { GatewayConfig.CONTENT_PROXY_MAX_CONCURRENT },
            waitMs = GatewayConfig.CONTENT_PROXY_WAIT_MS,
        ) {
            try {
                val request = Request.Builder()
                    .url(upstreamUrl)
                    .header("User-Agent", GatewayConfig.USER_AGENT)
                    .header("Referer", referer)
                    .header("Accept-Encoding", "identity")
                    .get()
                    .build()
                binaryHttpClient.newCall(request).useAsyncResponse { response ->
                    if (!response.isSuccessful) {
                        throw HttpStatusException(
                            response.code, response.request.url, response.message, response.header(HttpHeaders.RetryAfter),
                        )
                    }
                    val body = response.body ?: throw IOException("empty upstream segment")
                    val source = body.source()
                    val format = withContext(Dispatchers.IO) { segmentFormat(source) }
                    val inspected = if (format == SegmentFormat.NEEDS_INSPECTION) {
                        val limit = if (GatewayConfig.memoryLiteActive) 6L * 1024 * 1024 else 12L * 1024 * 1024
                        withContext(Dispatchers.IO) {
                            val raw = body.readLimited(response.request.url, limit)
                            val output = HlsImageSegmentUnwrapper.maybeUnwrap(raw)
                            output to (output !== raw)
                        }
                    } else null
                    val ts = format == SegmentFormat.MPEG_TS || inspected?.first?.firstOrNull() == 0x47.toByte()
                    val contentType = if (ts) ContentType("video", "mp2t") else ContentType.Application.OctetStream
                    call.response.header(HttpHeaders.AccessControlAllowOrigin, "*")
                    call.response.header(HttpHeaders.CacheControl, "no-cache")
                    if (inspected != null) {
                        if (inspected.first.isEmpty()) throw IOException("empty upstream segment")
                        call.respondBytes(inspected.first, contentType)
                    } else {
                        if (source.buffer.size == 0L) throw IOException("empty upstream segment")
                        call.streamPlainSegment(body, contentType)
                    }
                    StreamDiagnostics.recordSegment(
                        httpStatus = 200,
                        latencyMs = elapsedMs(),
                        ok = true,
                        unwrapped = inspected?.second == true,
                        contentType = contentType.toString(),
                    )
                }
            } catch (exc: CancellationException) {
                throw exc
            } catch (exc: Exception) {
                StreamDiagnostics.recordSegment(
                    httpStatus = (exc as? HttpStatusException)?.code
                        ?: if (exc is InterruptedIOException) 504 else 502,
                    latencyMs = elapsedMs(),
                    ok = false,
                    unwrapped = false,
                    contentType = "",
                )
                throw exc
            }
            true
        }
        if (outcome == null) {
            StreamDiagnostics.recordProxyBusy()
            call.response.header(HttpHeaders.RetryAfter, "1")
            call.respond(HttpStatusCode.ServiceUnavailable, mapOf("error" to "content_proxy_busy", "transient" to true))
        }
    }

    private fun isM3u8Url(url: String): Boolean {
        val path = URL(url).path.lowercase()
        return path.endsWith(".m3u8") || path.endsWith(".m3u")
    }

    private fun buildPlaylistCandidates(upstreamUrl: String, parsed: URL): List<PlaylistFetchCandidate> {
        val candidates = mutableListOf<PlaylistFetchCandidate>()
        if (isDlhdHost(parsed.host)) {
            val path = parsed.file
            for (host in orderedDlhdEmbedHosts(parsed.host)) {
                val candidateUrl = URL(parsed.protocol, host, parsed.port, path).toString()
                candidates += PlaylistFetchCandidate(
                    url = candidateUrl,
                    referer = "https://${host.trimEnd('/')}/",
                    cooldownKey = hostKey(host),
                )
            }
        }
        val fallbackReferers = listOf(
            upstreamUrl,
            "${parsed.protocol}://${parsed.host}/",
            client.activeBaseUrl.trimEnd('/') + "/",
        )
        for (referer in fallbackReferers) {
            candidates += PlaylistFetchCandidate(url = upstreamUrl, referer = referer)
        }
        return candidates.distinctBy { "${it.url}|${it.referer}" }
    }

    private fun orderedDlhdEmbedHosts(primaryHost: String?): List<String> {
        val ordered = linkedSetOf<String>()
        primaryHost?.trim()?.lowercase()?.takeIf { it.isNotEmpty() }?.let { ordered += it }
        hostFromBase(client.activeBaseUrl)?.let { ordered += it }
        GatewayConfig.DLHD_EMBED_HOSTS.mapNotNull(::hostFromBase).forEach { ordered += it }
        val hosts = ordered.toList()
        val eligible = hosts.filterNot { isDlhdHostCoolingDown(it) }
        return eligible.ifEmpty { hosts }
    }

    private fun isDlhdHostCoolingDown(host: String): Boolean {
        val key = hostKey(host)
        if (key.isEmpty()) return false
        val retryAt = synchronized(dlhdHostLock) { dlhdHostCooldownUntilMs[key] } ?: return false
        if (System.currentTimeMillis() >= retryAt) {
            synchronized(dlhdHostLock) {
                dlhdHostCooldownUntilMs.remove(key)
                dlhdHostFailureCounts.remove(key)
            }
            return false
        }
        return true
    }

    private fun markDlhdHostFailure(host: String) {
        val key = hostKey(host)
        if (key.isEmpty()) return
        val now = System.currentTimeMillis()
        val nextCount = synchronized(dlhdHostLock) {
            val next = (dlhdHostFailureCounts[key] ?: 0) + 1
            dlhdHostFailureCounts[key] = next
            next
        }
        val backoff = min(
            GatewayConfig.DLHD_HOST_COOLDOWN_BASE_MS * (1L shl min(nextCount - 1, 4)),
            GatewayConfig.DLHD_HOST_COOLDOWN_MAX_MS,
        )
        synchronized(dlhdHostLock) {
            dlhdHostCooldownUntilMs[key] = now + backoff
        }
    }

    private fun markDlhdHostSuccess(host: String) {
        val key = hostKey(host)
        if (key.isEmpty()) return
        synchronized(dlhdHostLock) {
            dlhdHostFailureCounts.remove(key)
            dlhdHostCooldownUntilMs.remove(key)
        }
    }

    private fun isDlhdHost(host: String): Boolean =
        GatewayConfig.DADDYLIVE_HOSTS.any { hostMatches(host.lowercase(), it) }

    private fun hostFromBase(baseUrl: String): String? =
        runCatching { URL(baseUrl).host.lowercase() }.getOrNull()

    private fun hostMatches(host: String, token: String): Boolean =
        host == token || host.endsWith(".$token")

    private fun hostKey(hostOrUrl: String): String =
        runCatching { URL(hostOrUrl).host.lowercase() }.getOrNull()
            ?: hostOrUrl.trim().lowercase()

    private data class PlaylistFetchCandidate(
        val url: String,
        val referer: String,
        val cooldownKey: String? = null,
    )

}
