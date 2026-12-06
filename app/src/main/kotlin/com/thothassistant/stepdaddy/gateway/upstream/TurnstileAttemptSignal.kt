package com.thothassistant.stepdaddy.gateway.upstream

import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.coroutineContext

/**
 * Coroutine-context marker carried through one mirror attempt. [ResportzParser] flags it
 * when the dembed Turnstile / playlist-token handshake starts or fails, so the mirror
 * walk can tell "mirror timed out" from "Turnstile was still solving" (the latter must
 * never strike the mirror or the global breaker).
 */
class TurnstileAttemptSignal(
    /** False for background resolves: may reuse cached tickets but never start a solve. */
    val allowSolve: Boolean = true,
) : AbstractCoroutineContextElement(Key) {
    companion object Key : CoroutineContext.Key<TurnstileAttemptSignal> {
        suspend fun current(): TurnstileAttemptSignal? = coroutineContext[Key]
    }

    @Volatile
    var handshakeStarted: Boolean = false
        private set

    @Volatile
    var failureReason: String? = null
        private set

    /** Hub walk finished and the reserved (NonCancellable) m3u8 fetch is in flight. */
    @Volatile
    var m3u8Reserved: Boolean = false
        private set

    /** The mirror served its watch page — later slowness is hub/CDN, not this mirror. */
    @Volatile
    var mirrorResponded: Boolean = false
        private set

    fun markMirrorResponded() {
        mirrorResponded = true
    }

    val involvedTurnstile: Boolean
        get() = handshakeStarted || failureReason != null

    fun markM3u8Reserved() {
        m3u8Reserved = true
        mirrorResponded = true
    }

    fun markStarted() {
        handshakeStarted = true
    }

    fun markFailed(reason: String) {
        failureReason = reason
    }
}

/**
 * Marks a background resolve (event health probes, boot warmup, canaries, watchdog). The
 * single headless Turnstile solver is reserved for user playback.
 */
object BackgroundResolve : AbstractCoroutineContextElement(BackgroundResolve.Key) {
    object Key : CoroutineContext.Key<BackgroundResolve>

    suspend fun isActive(): Boolean = coroutineContext[Key] != null

    const val DEFERRED_REASON = "turnstile_deferred_background"
    const val USER_ACTIVE_REASON = "background_deferred_user_stream_active"
}

/** Background resolve skipped so a live user stream keeps the upstream slots and solver. */
class BackgroundResolveDeferredException(channelId: String) :
    Exception("${BackgroundResolve.USER_ACTIVE_REASON} channel=$channelId")
