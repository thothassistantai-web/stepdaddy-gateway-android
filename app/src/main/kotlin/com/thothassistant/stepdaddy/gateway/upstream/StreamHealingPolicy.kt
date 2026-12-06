package com.thothassistant.stepdaddy.gateway.upstream

import android.util.Log

/**
 * Applies [HealingAction] recommendations from [DaddyLiveErrorClassifier] without
 * greenfielding a second watchdog. Callers (DaddyLiveClient / StreamHealthWatchdog)
 * supply the side-effect hooks so this stays unit-testable.
 */
object StreamHealingPolicy {
    private const val TAG = "StreamHealth"

    data class Decision(
        val errorClass: DaddyLiveErrorClass,
        val actions: List<HealingAction>,
    )

    fun decide(exc: Exception): Decision {
        val klass = DaddyLiveErrorClassifier.classify(exc)
        return Decision(klass, DaddyLiveErrorClassifier.recommendedActions(klass))
    }

    /**
     * Execute heal hooks for [decision]. Returns the actions that were accepted
     * (hooks may no-op when already cooling down).
     */
    suspend fun apply(
        channelId: String,
        decision: Decision,
        hooks: Hooks,
    ): List<HealingAction> {
        val applied = mutableListOf<HealingAction>()
        for (action in decision.actions) {
            val ok = when (action) {
                HealingAction.NOOP -> true
                HealingAction.BACKOFF_RETRY -> {
                    hooks.noteBackoff(channelId, decision.errorClass)
                    true
                }
                HealingAction.SOFT_SERVE_STALE -> hooks.preferStale(channelId)
                HealingAction.REFRESH_TURNSTILE -> hooks.refreshTurnstile(channelId)
                HealingAction.SWITCH_MIRROR -> hooks.rotateMirror(channelId, decision.errorClass)
                HealingAction.INVALIDATE_CHANNEL -> hooks.invalidateChannel(channelId)
                HealingAction.REFRESH_DOMAIN_RELAY -> hooks.refreshDomainRelay()
                HealingAction.ESCALATE_OUTAGE -> hooks.escalateOutage(decision.errorClass)
            }
            if (ok) {
                applied += action
                Log.i(
                    TAG,
                    "heal class=${decision.errorClass} channel=$channelId action=$action",
                )
            }
        }
        return applied
    }

    interface Hooks {
        fun noteBackoff(channelId: String, klass: DaddyLiveErrorClass)
        suspend fun preferStale(channelId: String): Boolean
        suspend fun refreshTurnstile(channelId: String): Boolean
        suspend fun rotateMirror(channelId: String, klass: DaddyLiveErrorClass): Boolean
        suspend fun invalidateChannel(channelId: String): Boolean
        suspend fun refreshDomainRelay(): Boolean
        suspend fun escalateOutage(klass: DaddyLiveErrorClass): Boolean
    }
}
