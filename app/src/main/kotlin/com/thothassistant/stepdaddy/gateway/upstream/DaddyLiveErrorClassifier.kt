package com.thothassistant.stepdaddy.gateway.upstream

import kotlinx.coroutines.TimeoutCancellationException
import okhttp3.HttpUrl

/**
 * Classifies DaddyLive / edge-CDN failures so healers can act per-class instead of
 * treating every 403/timeout as a global mirror outage.
 */
enum class DaddyLiveErrorClass {
    /** Upstream fetch semaphore saturated — TiviMate-visible HTTP 503. */
    BUSY,

    /**
     * dembed Turnstile WebView did not yield a token (poll_timeout / webview timeout).
     * Distinct from [BUSY] — fail-fast + soft-serve; do not mark mirrors dead.
     */
    TURNSTILE_TIMEOUT,

    /** Edge playlist-token / player-CDN auth failure after a ticket existed (usually HTTP 403). */
    TOKEN_403,

    /** Shared dlhd mirror API / connectivity death — safe to cool that mirror. */
    MIRROR_DEAD,

    /** Resolve or hub/CDN timed out (non-Turnstile). */
    TIMEOUT,

    /** Per-channel embed/scrape miss — never poison the shared mirror pool. */
    CHANNEL_SPECIFIC,

    /** Global outage / cache-serve mode. */
    OUTAGE,

    /** Catch-all. */
    UNKNOWN,
}

/** Recommended heal steps for a classified failure (ordered, cheapest first). */
enum class HealingAction {
    BACKOFF_RETRY,
    SOFT_SERVE_STALE,
    REFRESH_TURNSTILE,
    SWITCH_MIRROR,
    INVALIDATE_CHANNEL,
    REFRESH_DOMAIN_RELAY,
    ESCALATE_OUTAGE,
    NOOP,
}

object DaddyLiveErrorClassifier {
    fun classify(exc: Exception): DaddyLiveErrorClass {
        if (exc is TimeoutCancellationException) return DaddyLiveErrorClass.TIMEOUT
        if (exc is TurnstileHandshakeException) {
            return if (isTurnstileTimeoutMessage(exc.message.orEmpty())) {
                DaddyLiveErrorClass.TURNSTILE_TIMEOUT
            } else {
                DaddyLiveErrorClass.TOKEN_403
            }
        }

        val message = exc.message.orEmpty()
        if (message == "upstream_busy") return DaddyLiveErrorClass.BUSY
        if (message == "upstream_outage") return DaddyLiveErrorClass.OUTAGE
        if (message == "turnstile_busy" || isTurnstileTimeoutMessage(message)) {
            return DaddyLiveErrorClass.TURNSTILE_TIMEOUT
        }
        if (message.contains("upstream_timeout", ignoreCase = true)) return DaddyLiveErrorClass.TIMEOUT
        if (message.contains("No mirrors available", ignoreCase = true)) return DaddyLiveErrorClass.MIRROR_DEAD

        val status = exc as? HttpStatusException
        if (status != null && status.code == 403) {
            return if (isPlayerCdnUrl(status.url) || isXameleonUrl(status.url)) {
                DaddyLiveErrorClass.TOKEN_403
            } else {
                DaddyLiveErrorClass.MIRROR_DEAD
            }
        }
        if (isPlaylistTokenMessage(message)) return DaddyLiveErrorClass.TOKEN_403
        if (message.contains("turnstile", ignoreCase = true)) {
            return if (isTurnstileTimeoutMessage(message)) {
                DaddyLiveErrorClass.TURNSTILE_TIMEOUT
            } else {
                DaddyLiveErrorClass.TOKEN_403
            }
        }
        if (
            message.contains("timeout", ignoreCase = true) ||
            message.contains("timed out", ignoreCase = true)
        ) {
            return DaddyLiveErrorClass.TIMEOUT
        }
        if (isChannelSpecificError(exc)) return DaddyLiveErrorClass.CHANNEL_SPECIFIC
        if (isConnectivityFailure(exc) || looksLikeMirrorApiFault(exc)) {
            return DaddyLiveErrorClass.MIRROR_DEAD
        }
        return DaddyLiveErrorClass.UNKNOWN
    }

    fun recommendedActions(klass: DaddyLiveErrorClass): List<HealingAction> = when (klass) {
        DaddyLiveErrorClass.BUSY -> listOf(
            HealingAction.SOFT_SERVE_STALE,
            HealingAction.BACKOFF_RETRY,
            HealingAction.NOOP,
        )
        DaddyLiveErrorClass.TURNSTILE_TIMEOUT -> listOf(
            HealingAction.SOFT_SERVE_STALE,
            HealingAction.BACKOFF_RETRY,
            HealingAction.REFRESH_TURNSTILE,
            HealingAction.NOOP,
        )
        DaddyLiveErrorClass.TOKEN_403 -> listOf(
            HealingAction.REFRESH_TURNSTILE,
            HealingAction.INVALIDATE_CHANNEL,
            HealingAction.SOFT_SERVE_STALE,
            HealingAction.BACKOFF_RETRY,
        )
        DaddyLiveErrorClass.MIRROR_DEAD -> listOf(
            HealingAction.SWITCH_MIRROR,
            HealingAction.REFRESH_DOMAIN_RELAY,
            HealingAction.SOFT_SERVE_STALE,
            HealingAction.ESCALATE_OUTAGE,
        )
        DaddyLiveErrorClass.TIMEOUT -> listOf(
            HealingAction.SOFT_SERVE_STALE,
            HealingAction.BACKOFF_RETRY,
            HealingAction.SWITCH_MIRROR,
        )
        DaddyLiveErrorClass.CHANNEL_SPECIFIC -> listOf(
            HealingAction.INVALIDATE_CHANNEL,
            HealingAction.SOFT_SERVE_STALE,
            HealingAction.BACKOFF_RETRY,
        )
        DaddyLiveErrorClass.OUTAGE -> listOf(
            HealingAction.SOFT_SERVE_STALE,
            HealingAction.REFRESH_DOMAIN_RELAY,
            HealingAction.BACKOFF_RETRY,
        )
        DaddyLiveErrorClass.UNKNOWN -> listOf(
            HealingAction.SOFT_SERVE_STALE,
            HealingAction.BACKOFF_RETRY,
        )
    }

    /** HTTP status TiviMate / ExoPlayer should see for this class. */
    fun httpStatusFor(klass: DaddyLiveErrorClass): Int = when (klass) {
        DaddyLiveErrorClass.BUSY -> 503
        DaddyLiveErrorClass.OUTAGE -> 503
        DaddyLiveErrorClass.TURNSTILE_TIMEOUT -> 504
        DaddyLiveErrorClass.TIMEOUT -> 504
        DaddyLiveErrorClass.TOKEN_403 -> 502
        DaddyLiveErrorClass.MIRROR_DEAD -> 502
        DaddyLiveErrorClass.CHANNEL_SPECIFIC -> 502
        DaddyLiveErrorClass.UNKNOWN -> 502
    }

    fun isTransientError(exc: Exception): Boolean {
        return when (classify(exc)) {
            DaddyLiveErrorClass.BUSY,
            DaddyLiveErrorClass.TURNSTILE_TIMEOUT,
            DaddyLiveErrorClass.TIMEOUT,
            DaddyLiveErrorClass.OUTAGE,
            -> true
            else -> false
        }
    }

    fun isTurnstileTimeoutMessage(message: String): Boolean {
        val m = message.lowercase()
        if (m == "turnstile_busy") return true
        // Provider disabled: soft-serve instead of TOKEN_403 purge/retry loops.
        if (m.contains("turnstile_ticket_provider_unconfigured")) return true
        // Per-channel cooldown after a handshake failure — fail fast with 504, no mirror strike.
        if (m.contains("turnstile_cooldown")) return true
        if (m.contains("turnstile_solver_paused")) return true
        if (m.contains("poll_timeout")) return true
        if (m.contains("turnstile_webview_timeout")) return true
        if (m.contains("turnstile_webview_poll_timeout")) return true
        if (m.contains("turnstile") && m.contains("timeout")) return true
        return false
    }

    fun isCdnFetchError(exc: Exception): Boolean {
        val status = exc as? HttpStatusException
        if (status != null) {
            return isPlayerCdnUrl(status.url)
        }
        val message = exc.message.orEmpty()
        return message.contains("xameleon", ignoreCase = true) ||
            message.contains("playlist-token", ignoreCase = true) ||
            EDGE_CDN_HOST_HINTS.any { message.contains(it, ignoreCase = true) }
    }

    fun isConnectivityFailure(exc: Exception): Boolean {
        val message = exc.message.orEmpty()
        if (message.contains("resportz watch", ignoreCase = true)) return false
        if (message.contains("embed CDN", ignoreCase = true)) return false
        if (message.contains("embed stub", ignoreCase = true)) return false
        if (message.contains("failed to connect", ignoreCase = true)) return true
        if (message.contains("unable to resolve host", ignoreCase = true)) return true
        if (message.contains("connection reset", ignoreCase = true)) return true
        if (message.contains("network is unreachable", ignoreCase = true)) return true
        if (message.contains("timeout", ignoreCase = true)) return true
        return false
    }

    /** Only resportz watch / mirror API faults should poison the shared mirror pool. */
    fun shouldMarkMirrorDead(exc: Exception): Boolean {
        // Never poison mirrors for busy / Turnstile / edge playlist-token 403s.
        val message = exc.message.orEmpty()
        if (message == "upstream_busy" || message == "upstream_outage") return false
        if (exc is TurnstileHandshakeException) return false
        if (isCdnFetchError(exc)) return false
        return looksLikeMirrorApiFault(exc)
    }

    private fun looksLikeMirrorApiFault(exc: Exception): Boolean {
        val status = exc as? HttpStatusException
        if (status != null && status.code == 403 && isPlayerCdnUrl(status.url)) return false
        if (status != null && status.code == 403 && !isXameleonUrl(status.url)) return true
        val message = exc.message.orEmpty()
        if (isPlaylistTokenMessage(message)) return false
        if (message.contains("HTTP 403") && !message.contains("xameleon", ignoreCase = true)) return true
        if (message.contains("resportz watch", ignoreCase = true)) return false
        if (message.startsWith("HTTP ") && message.contains("resportz", ignoreCase = true)) return true
        return false
    }

    /** Resportz scrape misses are per-channel; do not poison the shared mirror pool. */
    fun isChannelSpecificError(exc: Exception): Boolean {
        if (exc is TurnstileHandshakeException) return true
        val status = exc as? HttpStatusException
        if (status != null && status.code == 403 && isPlayerCdnUrl(status.url)) return true
        if (status != null && status.code == 403 && isXameleonUrl(status.url)) return true
        val message = exc.message.orEmpty()
        if (isPlaylistTokenMessage(message)) return true
        if (message.contains("turnstile", ignoreCase = true)) return true
        if (message.contains("HTTP 403") && message.contains("xameleon", ignoreCase = true)) return true
        if (message.contains("encoded m3u8", ignoreCase = true)) return true
        if (message.contains("iframe source", ignoreCase = true)) return true
        if (message.contains("embed stub host", ignoreCase = true)) return true
        if (message.contains("embed CDN unreachable", ignoreCase = true)) return true
        if (message.contains("embed blocked", ignoreCase = true)) return true
        if (message.contains("empty iframe", ignoreCase = true)) return true
        if (message.contains("empty encoded source", ignoreCase = true)) return true
        return false
    }

    /** Only count failures toward per-channel cache purge when the channel's own upstream/CDN broke. */
    fun isChannelSpecificStreamFailure(exc: Exception): Boolean {
        return when (classify(exc)) {
            DaddyLiveErrorClass.BUSY,
            DaddyLiveErrorClass.TURNSTILE_TIMEOUT,
            DaddyLiveErrorClass.TIMEOUT,
            DaddyLiveErrorClass.OUTAGE,
            DaddyLiveErrorClass.MIRROR_DEAD,
            -> false
            DaddyLiveErrorClass.TOKEN_403,
            DaddyLiveErrorClass.CHANNEL_SPECIFIC,
            -> true
            DaddyLiveErrorClass.UNKNOWN -> {
                val status = exc as? HttpStatusException
                if (status != null) {
                    if (status.code == 403 && isXameleonUrl(status.url)) return true
                    if (status.code == 403) return false
                }
                val message = exc.message.orEmpty()
                if (message.contains("stream_not_found", ignoreCase = true)) return false
                if (message.contains("HTTP 502") || message.contains("HTTP 504") || message.contains("HTTP 500")) {
                    return true
                }
                true
            }
        }
    }

    fun shouldPurgeUpstreamCache(reason: Exception?): Boolean {
        if (reason == null) return true
        return isChannelSpecificStreamFailure(reason)
    }

    fun isXameleonUrl(url: HttpUrl): Boolean =
        GatewayConfig.XAMELEON_HOSTS.any { host -> url.host.contains(host, ignoreCase = true) }

    /** DaddyLive player CDNs (edge.* playlist + playlist-token) — not dlhd mirror hosts. */
    fun isPlayerCdnUrl(url: HttpUrl): Boolean {
        if (isXameleonUrl(url)) return true
        val host = url.host.lowercase()
        if (host.startsWith("edge.")) return true
        if (url.encodedPath.contains("playlist-token")) return true
        return EDGE_CDN_HOST_HINTS.any { host.contains(it) }
    }

    private fun isPlaylistTokenMessage(message: String): Boolean =
        message.contains("playlist-token", ignoreCase = true) ||
            EDGE_CDN_HOST_HINTS.any { message.contains(it, ignoreCase = true) }

    private val EDGE_CDN_HOST_HINTS = listOf(
        "wedd48c",
        "cowedd",
        "wedd4855",
        "edge.wedd",
        "edge.cowedd",
    )
}
