package com.thothassistant.stepdaddy.gateway.upstream

import com.thothassistant.stepdaddy.gateway.diagnostics.RuntimeTuneRuntime
import java.util.concurrent.atomic.AtomicLong

/**
 * Tracks whether a user (TiviMate/ExoPlayer) is currently pulling a stream so background
 * warmup never competes with live playback for upstream slots or heap.
 */
object UserStreamActivity {
    private val lastTouchMs = AtomicLong(0L)

    /** Call from playlist (`/tivimate-stream`) and segment (`/content`) routes. */
    fun touch(nowMs: Long = System.currentTimeMillis()) {
        lastTouchMs.set(nowMs)
    }

    fun isActive(
        nowMs: Long = System.currentTimeMillis(),
        windowMs: Long = GatewayConfig.USER_STREAM_ACTIVE_WINDOW_MS,
    ): Boolean {
        if (RuntimeTuneRuntime.contentProxyLimiter.inFlight > 0) return true
        val last = lastTouchMs.get()
        return last > 0L && nowMs - last < windowMs
    }

    internal fun resetForTest() {
        lastTouchMs.set(0L)
    }
}
