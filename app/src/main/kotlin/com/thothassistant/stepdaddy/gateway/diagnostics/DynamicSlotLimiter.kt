package com.thothassistant.stepdaddy.gateway.diagnostics

import kotlinx.coroutines.delay
import java.util.concurrent.atomic.AtomicInteger

/**
 * Concurrency limiter whose max slots can change at runtime (unlike a fixed [kotlinx.coroutines.sync.Semaphore]).
 */
class DynamicSlotLimiter {
    private val active = AtomicInteger(0)

    val inFlight: Int
        get() = active.get()

    /**
     * @return null if [waitMs] elapsed without acquiring a slot.
     */
    suspend fun <T> withSlot(
        limit: () -> Int,
        waitMs: Long,
        block: suspend () -> T,
    ): T? {
        if (!tryAcquire(limit, waitMs)) return null
        try {
            return block()
        } finally {
            // Always release even when block() is cancelled via withTimeout.
            release()
        }
    }

    /**
     * Acquire one slot without running a block — callers must [release] (or release early
     * before a long Turnstile WebView wait so other resolves are not wedged).
     */
    suspend fun tryAcquire(limit: () -> Int, waitMs: Long): Boolean {
        val deadlineNs = System.nanoTime() + waitMs.coerceAtLeast(0L) * 1_000_000L
        while (true) {
            val lim = limit().coerceIn(1, 32)
            while (true) {
                val cur = active.get()
                if (cur >= lim) break
                if (active.compareAndSet(cur, cur + 1)) {
                    return true
                }
            }
            if (System.nanoTime() >= deadlineNs) return false
            delay(25)
        }
    }

    fun release() {
        active.updateAndGet { cur -> (cur - 1).coerceAtLeast(0) }
    }
}
