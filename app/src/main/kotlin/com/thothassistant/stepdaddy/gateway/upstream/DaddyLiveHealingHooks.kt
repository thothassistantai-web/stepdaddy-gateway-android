package com.thothassistant.stepdaddy.gateway.upstream

import android.util.Log

/**
 * [StreamHealingPolicy.Hooks] for [DaddyLiveClient]. Never opens the global lockout
 * directly — escalation only requests a confirming mirror API probe.
 */
internal class DaddyLiveHealingHooks(
    private val hasStaleFor: suspend (channelId: String) -> Boolean,
    private val markServedStale: () -> Unit,
    private val clearAuthCaches: (reason: String) -> Unit,
    private val invalidateChannel: suspend (channelId: String) -> Unit,
    private val requestDomainRelayRefresh: () -> Unit,
    private val requestMirrorProbe: (reason: String) -> Unit,
    private val recordHealingAction: (String) -> Unit,
) : StreamHealingPolicy.Hooks {
    override fun noteBackoff(channelId: String, klass: DaddyLiveErrorClass) {
        Log.d(TAG, "backoff class=$klass channel=$channelId")
    }

    override suspend fun preferStale(channelId: String): Boolean {
        if (hasStaleFor(channelId)) markServedStale()
        return true
    }

    override suspend fun refreshTurnstile(channelId: String): Boolean {
        clearAuthCaches("token403:$channelId")
        recordHealingAction("refresh_turnstile channel=$channelId")
        return true
    }

    override suspend fun rotateMirror(channelId: String, klass: DaddyLiveErrorClass): Boolean {
        if (klass == DaddyLiveErrorClass.MIRROR_DEAD) requestDomainRelayRefresh()
        return true
    }

    override suspend fun invalidateChannel(channelId: String): Boolean {
        invalidateChannel.invoke(channelId)
        return true
    }

    override suspend fun refreshDomainRelay(): Boolean {
        requestDomainRelayRefresh()
        return true
    }

    override suspend fun escalateOutage(klass: DaddyLiveErrorClass): Boolean {
        requestMirrorProbe("classified_$klass")
        return true
    }

    companion object {
        private const val TAG = "DaddyLiveClient"
    }
}
