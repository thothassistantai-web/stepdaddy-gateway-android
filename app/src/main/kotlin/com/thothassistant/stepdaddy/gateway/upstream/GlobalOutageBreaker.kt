package com.thothassistant.stepdaddy.gateway.upstream

import kotlin.math.min

/**
 * Global upstream lockout (all-channel 503 / stale-only) breaker.
 *
 * - Opens only on mirror-level failure (watch page / channel API unreachable across mirrors).
 * - Backoff starts at [baseMs] and doubles per consecutive open, capped at [maxMs].
 * - After backoff expires, exactly ONE half-open probe is admitted; success closes,
 *   failure reopens with a longer (capped) backoff.
 * - Any real stream / canary success closes immediately for every channel.
 *
 * Turnstile, channel-specific errors and unknown-channel 404s must never call [strike].
 */
class GlobalOutageBreaker(
    private val baseMs: () -> Long = { GatewayConfig.OUTAGE_BREAKER_BASE_MS },
    private val maxMs: () -> Long = { GatewayConfig.OUTAGE_BREAKER_MAX_MS },
    private val clock: () -> Long = System::currentTimeMillis,
) {
    enum class State { CLOSED, OPEN, HALF_OPEN }

    enum class Admission {
        /** Breaker closed — normal resolve. */
        PASS,
        /** This caller owns the single half-open probe; must report success/failure/release. */
        PROBE,
        /** Locked out — serve stale or fail fast. */
        BLOCKED,
    }

    private val lock = Any()
    private var state = State.CLOSED
    private var openUntilMs = 0L
    private var consecutiveOpens = 0
    private var probeInFlight = false
    private var lastBackoffMs = 0L

    fun state(): State = synchronized(lock) {
        refreshLocked()
        state
    }

    fun stateLabel(): String = when (state()) {
        State.CLOSED -> "closed"
        State.OPEN -> "open"
        State.HALF_OPEN -> "half_open"
    }

    /** True while OPEN (backoff running) or while a half-open probe is outstanding. */
    fun isLockedOut(): Boolean = synchronized(lock) {
        refreshLocked()
        when (state) {
            State.CLOSED -> false
            State.OPEN -> true
            State.HALF_OPEN -> probeInFlight
        }
    }

    fun admit(): Admission = synchronized(lock) {
        refreshLocked()
        when (state) {
            State.CLOSED -> Admission.PASS
            State.OPEN -> Admission.BLOCKED
            State.HALF_OPEN -> if (probeInFlight) {
                Admission.BLOCKED
            } else {
                probeInFlight = true
                Admission.PROBE
            }
        }
    }

    /**
     * Mirror-level failure strike. Opens (or reopens) the breaker with exponential,
     * capped backoff. Returns the backoff applied.
     */
    fun strike(): Long = synchronized(lock) {
        consecutiveOpens++
        val cap = maxMs().coerceAtLeast(1_000L)
        val base = baseMs().coerceIn(1_000L, cap)
        val backoff = min(base * (1L shl min(consecutiveOpens - 1, 6)), cap)
        lastBackoffMs = backoff
        openUntilMs = clock() + backoff
        state = State.OPEN
        probeInFlight = false
        backoff
    }

    /** Real stream, mirror canary, or probe success: close for all channels. Returns true if it was not closed. */
    fun recordSuccess(): Boolean = synchronized(lock) {
        val wasOpen = state != State.CLOSED
        state = State.CLOSED
        openUntilMs = 0L
        consecutiveOpens = 0
        probeInFlight = false
        wasOpen
    }

    /** Half-open probe failed at mirror level → reopen with longer backoff. */
    fun recordProbeFailure(): Long = strike()

    /** Half-open probe ended without a mirror verdict (Turnstile / channel-specific) — no strike. */
    fun releaseProbe() = synchronized(lock) {
        probeInFlight = false
    }

    fun remainingMs(): Long = synchronized(lock) {
        refreshLocked()
        if (state == State.OPEN) (openUntilMs - clock()).coerceAtLeast(0L) else 0L
    }

    fun openCount(): Int = synchronized(lock) { consecutiveOpens }

    fun lastBackoffMs(): Long = synchronized(lock) { lastBackoffMs }

    private fun refreshLocked() {
        if (state == State.OPEN && clock() >= openUntilMs) {
            state = State.HALF_OPEN
            probeInFlight = false
        }
    }
}
