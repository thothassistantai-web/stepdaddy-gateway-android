package com.thothassistant.stepdaddy.gateway.routes

import com.thothassistant.stepdaddy.gateway.GatewayEnvironment
import com.thothassistant.stepdaddy.gateway.diagnostics.StreamDiagnostics
import com.thothassistant.stepdaddy.gateway.upstream.ChannelNotFoundException
import com.thothassistant.stepdaddy.gateway.upstream.DaddyLiveClient
import com.thothassistant.stepdaddy.gateway.upstream.DaddyLiveErrorClassifier
import com.thothassistant.stepdaddy.gateway.upstream.DaddyLiveErrorClass
import com.thothassistant.stepdaddy.gateway.upstream.HlsErrorManifest
import com.thothassistant.stepdaddy.gateway.upstream.StreamHealingPolicy
import com.thothassistant.stepdaddy.gateway.upstream.UserStreamActivity
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
import io.ktor.server.request.httpMethod
import io.ktor.server.response.header
import io.ktor.server.response.respond
import io.ktor.server.response.respondBytes
import io.ktor.server.response.respondText
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import java.nio.charset.StandardCharsets

class StreamRoutes(
    private val environment: GatewayEnvironment,
    private val client: DaddyLiveClient,
) {
    suspend fun tivimateStream(call: ApplicationCall, channelId: String) {
        stream(
            call,
            channelId,
            attachmentName = "$channelId.m3u8",
            useProxy = true,
            hlsErrors = true,
        )
    }

    suspend fun genericStream(call: ApplicationCall, channelId: String) {
        stream(
            call,
            channelId,
            attachmentName = "$channelId.m3u8",
            attachment = true,
            useProxy = false,
            hlsErrors = false,
        )
    }

    private suspend fun stream(
        call: ApplicationCall,
        channelId: String,
        attachmentName: String,
        attachment: Boolean = false,
        useProxy: Boolean = false,
        hlsErrors: Boolean = false,
    ) {
        if (call.request.httpMethod.value == "HEAD") {
            call.respondText("", ContentType("application", "vnd.apple.mpegurl"))
            return
        }
        val id = channelId.trim()
        // Unknown / malformed ids ("00", "999999", "abc") → 404 before any mirror or hub fetch.
        if (!client.acceptsChannelId(id)) {
            StreamDiagnostics.recordResolve(
                channelId = id.take(32),
                httpStatus = 404,
                latencyMs = 0L,
                ok = false,
                detail = "not_found:unknown_channel_id",
            )
            respondStreamError(
                call,
                hlsErrors = hlsErrors,
                status = HttpStatusCode.NotFound,
                message = "channel not found",
            )
            return
        }
        UserStreamActivity.touch()
        val t0 = System.currentTimeMillis()
        try {
            val playlist = withContext(Dispatchers.IO) {
                withTimeout(client.streamFetchTimeoutMs()) {
                    client.resolveStream(
                        id,
                        useProxy = useProxy,
                        apiUrl = environment.loopbackBase(),
                    )
                }
            }
            val servedStale = client.wasLastServeFromStaleCache()
            client.noteStreamSuccess(id)
            if (attachment) {
                call.response.header(
                    HttpHeaders.ContentDisposition,
                    "attachment; filename=$attachmentName",
                )
            }
            val bytes = playlist.toByteArray(StandardCharsets.UTF_8)
            call.response.header(HttpHeaders.AccessControlAllowOrigin, "*")
            call.response.header(HttpHeaders.CacheControl, "no-cache")
            if (servedStale) {
                call.response.header("X-StepDaddy-Cache", "stale-good")
            }
            StreamDiagnostics.recordResolve(
                channelId = id,
                httpStatus = 200,
                latencyMs = System.currentTimeMillis() - t0,
                ok = true,
                detail = if (servedStale) "stale" else "live",
            )
            call.respondBytes(
                bytes = bytes,
                contentType = ContentType("application", "vnd.apple.mpegurl"),
            )
        } catch (_: TimeoutCancellationException) {
            val stale = client.tryStaleStreamPlaylist(
                id,
                useProxy = useProxy,
                apiUrl = environment.loopbackBase(),
            )
            if (stale != null) {
                if (attachment) {
                    call.response.header(
                        HttpHeaders.ContentDisposition,
                        "attachment; filename=$attachmentName",
                    )
                }
                call.response.header(HttpHeaders.AccessControlAllowOrigin, "*")
                call.response.header(HttpHeaders.CacheControl, "no-cache")
                call.response.header("X-StepDaddy-Cache", "stale-good")
                StreamDiagnostics.recordResolve(
                    channelId = id,
                    httpStatus = 200,
                    latencyMs = System.currentTimeMillis() - t0,
                    ok = true,
                    detail = "stale",
                )
                call.respondBytes(
                    bytes = stale.toByteArray(StandardCharsets.UTF_8),
                    contentType = ContentType("application", "vnd.apple.mpegurl"),
                )
                return
            }
            client.noteStreamFailure(id, IllegalStateException("upstream_timeout"))
            StreamDiagnostics.recordResolve(
                channelId = id,
                httpStatus = 504,
                latencyMs = System.currentTimeMillis() - t0,
                ok = false,
                detail = "timeout:upstream_timeout",
            )
            respondStreamError(
                call,
                hlsErrors = hlsErrors,
                status = HttpStatusCode.GatewayTimeout,
                message = "upstream timeout — retry shortly",
                retryAfter = "3",
            )
        } catch (exc: CancellationException) {
            throw exc
        } catch (_: ChannelNotFoundException) {
            StreamDiagnostics.recordResolve(
                channelId = id,
                httpStatus = 404,
                latencyMs = System.currentTimeMillis() - t0,
                ok = false,
                detail = "not_found:unknown_channel_id",
            )
            respondStreamError(
                call,
                hlsErrors = hlsErrors,
                status = HttpStatusCode.NotFound,
                message = "channel not found",
            )
        } catch (_: IndexOutOfBoundsException) {
            client.noteStreamFailure(id, IllegalStateException("stream_not_found"))
            StreamDiagnostics.recordResolve(
                channelId = id,
                httpStatus = 404,
                latencyMs = System.currentTimeMillis() - t0,
                ok = false,
                detail = "not_found",
            )
            respondStreamError(
                call,
                hlsErrors = hlsErrors,
                status = HttpStatusCode.NotFound,
                message = "channel not found",
            )
        } catch (exc: Exception) {
            client.noteStreamFailure(id, exc)
            val decision = StreamHealingPolicy.decide(exc)
            val transient = DaddyLiveErrorClassifier.isTransientError(exc)
            val status = HttpStatusCode.fromValue(
                DaddyLiveErrorClassifier.httpStatusFor(decision.errorClass),
            )
            val detail = "${decision.errorClass.name.lowercase()}:${exc.message?.take(60).orEmpty()}"
            StreamDiagnostics.recordResolve(
                channelId = id,
                httpStatus = status.value,
                latencyMs = System.currentTimeMillis() - t0,
                ok = false,
                detail = detail,
            )
            val message = when (decision.errorClass) {
                DaddyLiveErrorClass.OUTAGE ->
                    "upstream connectivity degraded; serving cached entries when available"
                DaddyLiveErrorClass.BUSY -> "upstream_busy"
                DaddyLiveErrorClass.TURNSTILE_TIMEOUT -> "turnstile_timeout — retry shortly"
                DaddyLiveErrorClass.TOKEN_403 -> "playlist_token_forbidden"
                DaddyLiveErrorClass.TIMEOUT -> "upstream timeout — retry shortly"
                else -> exc.message ?: "upstream_error"
            }
            respondStreamError(
                call,
                hlsErrors = hlsErrors,
                status = status,
                message = message,
                retryAfter = if (transient) "3" else null,
            )
        }
    }

    private suspend fun respondStreamError(
        call: ApplicationCall,
        hlsErrors: Boolean,
        status: HttpStatusCode,
        message: String,
        retryAfter: String? = null,
    ) {
        if (retryAfter != null) {
            call.response.header(HttpHeaders.RetryAfter, retryAfter)
        }
        if (hlsErrors) {
            call.response.header(HttpHeaders.AccessControlAllowOrigin, "*")
            call.response.header(HttpHeaders.CacheControl, "no-cache")
            call.respondText(
                HlsErrorManifest.build(message),
                ContentType("application", "vnd.apple.mpegurl"),
                status,
            )
            return
        }
        call.respond(
            status,
            mapOf("error" to message, "transient" to (retryAfter != null)),
        )
    }

}
