package com.thothassistant.stepdaddy.gateway.upstream

import java.io.IOException
import kotlinx.coroutines.TimeoutCancellationException

/** One mirror attempt exceeded its wall clock with no Turnstile handshake involved. */
class MirrorAttemptTimeoutException(baseUrl: String, budgetMs: Long) :
    IOException("Mirror timeout on ${baseUrl.trimEnd('/')} (${budgetMs}ms)")

/** The mirror answered (watch page OK) but the third-party hub / CDN m3u8 stalled. */
class ChannelHubTimeoutException(channelId: String, baseUrl: String) :
    IOException("Hub timeout for channel $channelId via ${baseUrl.trimEnd('/')} (mirror responded)")

/**
 * Every attempted mirror failed at mirror level (watch page / hub unreachable). Only this
 * outcome (confirmed by a mirror API probe) may arm the global lockout.
 */
class MirrorsUnreachableException(channelId: String, attempted: Int) :
    IOException("No mirrors available for channel $channelId (mirror_unreachable attempted=$attempted)")

/** How a failed mirror attempt must be booked. */
enum class MirrorFailureVerdict {
    /** dembed Turnstile / playlist-token / page-ticket — per-channel cooldown only. */
    TURNSTILE,
    /** Embed/scrape miss for this channel on this mirror — channel×mirror cooldown only. */
    CHANNEL_SPECIFIC,
    /** Watch page / hub / connect failure — strikes the mirror. */
    MIRROR_FAILURE,
    /** Anything else — no strike. */
    OTHER,
    ;

    companion object {
        fun of(exc: Throwable, signal: TurnstileAttemptSignal?): MirrorFailureVerdict {
            if (signal?.involvedTurnstile == true) return TURNSTILE
            if (isTurnstileFailure(exc)) return TURNSTILE
            if (exc is ChannelNotFoundException) return OTHER
            if (exc is ChannelHubTimeoutException) return CHANNEL_SPECIFIC
            if (exc is MirrorAttemptTimeoutException) return MIRROR_FAILURE
            // Escaped inner timeouts come from the reserved CDN m3u8 fetch (hub HTML timeouts
            // are caught inside the parser) — a channel CDN stall, not a mirror outage.
            if (exc is TimeoutCancellationException) return CHANNEL_SPECIFIC
            val asException = exc as? Exception ?: return OTHER
            if (DaddyLiveErrorClassifier.isChannelSpecificError(asException)) return CHANNEL_SPECIFIC
            if (
                DaddyLiveErrorClassifier.isConnectivityFailure(asException) ||
                DaddyLiveErrorClassifier.shouldMarkMirrorDead(asException)
            ) {
                return MIRROR_FAILURE
            }
            return OTHER
        }

        /** Walks the cause chain: resportz wraps handshake errors in IllegalStateException. */
        fun isTurnstileFailure(exc: Throwable): Boolean {
            var cur: Throwable? = exc
            var depth = 0
            while (cur != null && depth < 8) {
                if (cur is TurnstileHandshakeException) return true
                val msg = cur.message.orEmpty()
                if (DaddyLiveErrorClassifier.isTurnstileTimeoutMessage(msg)) return true
                if (TURNSTILE_HINTS.any { msg.contains(it, ignoreCase = true) }) return true
                cur = cur.cause
                depth++
            }
            return false
        }

        fun turnstileReason(exc: Throwable, signal: TurnstileAttemptSignal?): String {
            signal?.failureReason?.let { return it }
            var cur: Throwable? = exc
            var depth = 0
            while (cur != null && depth < 8) {
                if (cur is TurnstileHandshakeException) return cur.message ?: "turnstile_failed"
                cur = cur.cause
                depth++
            }
            return if (signal?.handshakeStarted == true) "turnstile_timeout" else "turnstile_failed"
        }

        private val TURNSTILE_HINTS = listOf(
            "playlist_token_http_",
            "playlist-token",
            "page_ticket_",
            "dembed_challenge_missing",
            "turnstile",
        )
    }
}
