package com.thothassistant.stepdaddy.gateway.upstream

import java.util.concurrent.ConcurrentHashMap

/**
 * Per-channel cooldown after a Turnstile / playlist-token handshake failure. Turnstile
 * is a dembed (player CDN) gate, not a mirror fault — it must never strike mirrors or
 * the global breaker; instead that one channel serves stale / 504 for a short window.
 */
class TurnstileChannelCooldowns(
    private val cooldownMs: () -> Long = { GatewayConfig.TURNSTILE_CHANNEL_COOLDOWN_MS },
    private val clock: () -> Long = System::currentTimeMillis,
) {
    private val until = ConcurrentHashMap<String, Long>()

    fun record(channelId: String): Long {
        val id = channelId.trim()
        if (id.isEmpty()) return 0L
        val window = cooldownMs().coerceAtLeast(0L)
        until[id] = clock() + window
        return window
    }

    fun remainingMs(channelId: String): Long {
        val id = channelId.trim()
        val end = until[id] ?: return 0L
        val left = end - clock()
        if (left <= 0L) {
            until.remove(id, end)
            return 0L
        }
        return left
    }

    fun isCoolingDown(channelId: String): Boolean = remainingMs(channelId) > 0L

    fun clear(channelId: String) {
        until.remove(channelId.trim())
    }

    fun activeCount(): Int = until.count { it.value > clock() }
}
