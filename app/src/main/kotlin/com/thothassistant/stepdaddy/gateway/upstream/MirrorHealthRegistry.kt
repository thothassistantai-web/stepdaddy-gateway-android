package com.thothassistant.stepdaddy.gateway.upstream

import kotlin.math.min

/**
 * Per-mirror failure backoff (dlhd.pk / dlhd.st / thedaddy.pk …). Only mirror-level
 * faults (watch page / channel API unreachable, connect errors, hub timeouts without a
 * Turnstile handshake in progress) may call [recordFailure].
 */
class MirrorHealthRegistry(
    private val baseMs: () -> Long = { GatewayConfig.MIRROR_FAILURE_BACKOFF_BASE_MS },
    private val maxMs: () -> Long = { GatewayConfig.MIRROR_FAILURE_BACKOFF_MAX_MS },
    private val deadTtlMs: Long = GatewayConfig.DEAD_MIRROR_TTL_MS,
    private val clock: () -> Long = System::currentTimeMillis,
) {
    private val lock = Any()
    private val deadAtMs = mutableMapOf<String, Long>()
    private val failureCounts = mutableMapOf<String, Int>()
    private val retryAfterMs = mutableMapOf<String, Long>()

    fun isDead(baseUrl: String): Boolean = synchronized(lock) {
        val key = key(baseUrl)
        val failedAt = deadAtMs[key] ?: return false
        if (clock() - failedAt > deadTtlMs) {
            deadAtMs.remove(key)
            return false
        }
        true
    }

    fun isCoolingDown(baseUrl: String): Boolean = synchronized(lock) {
        val retryAt = retryAfterMs[key(baseUrl)] ?: return false
        clock() < retryAt
    }

    fun markAlive(baseUrl: String) = synchronized(lock) {
        val key = key(baseUrl)
        deadAtMs.remove(key)
        failureCounts.remove(key)
        retryAfterMs.remove(key)
    }

    /** Returns the backoff applied (capped at [maxMs]). */
    fun recordFailure(baseUrl: String): Long = synchronized(lock) {
        val key = key(baseUrl)
        val now = clock()
        val next = (failureCounts[key] ?: 0) + 1
        failureCounts[key] = next
        val cap = maxMs().coerceAtLeast(1_000L)
        val backoff = min(baseMs() * (1L shl min(next - 1, 6)), cap)
        retryAfterMs[key] = now + backoff
        if (backoff >= deadTtlMs) deadAtMs[key] = now
        backoff
    }

    fun failureCount(baseUrl: String): Int = synchronized(lock) { failureCounts[key(baseUrl)] ?: 0 }

    fun deadCount(): Int = synchronized(lock) { deadAtMs.size }

    fun hasFailures(): Boolean = synchronized(lock) { failureCounts.isNotEmpty() }

    /** Mirror whose cooldown ends soonest — used as a half-open candidate when all are cooling. */
    fun soonestRetry(candidates: List<String>): String? = synchronized(lock) {
        candidates.minByOrNull { retryAfterMs[key(it)] ?: 0L }
    }

    private fun key(baseUrl: String) = baseUrl.trimEnd('/')
}
