package com.thothassistant.stepdaddy.gateway.upstream

import android.content.Context
import android.util.Log
import com.thothassistant.stepdaddy.gateway.GatewayApp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Mirror reachability probes, canaries and maintenance for [DaddyLiveClient].
 *
 * The mirror API probe is the ONLY path allowed to strike the [GlobalOutageBreaker]
 * (every mirror must fail). Any probe / canary success closes the lockout for all channels.
 */
internal class DaddyLiveUpstreamMonitor(
    private val appContext: Context,
    private val scope: CoroutineScope,
    private val mirrorHealth: MirrorHealthRegistry,
    private val outageBreaker: GlobalOutageBreaker,
    private val candidateMirrors: () -> List<String>,
    private val fetchMirrorRows: suspend (baseUrl: String) -> List<*>,
    private val resolveCanary: suspend (channelId: String) -> Unit,
    private val recordHealingAction: (String) -> Unit,
) {
    private val mirrorProbeInFlight = AtomicBoolean(false)

    @Volatile
    var lastCanarySnapshot: CanarySnapshot = CanarySnapshot()
        private set

    @Volatile
    var lastMaintenanceMs: Long = 0L
        private set

    suspend fun probeMirrors(): Boolean {
        val probeTimeout = if (outageBreaker.isLockedOut()) {
            GatewayConfig.OUTAGE_PROBE_TIMEOUT_MS
        } else {
            GatewayConfig.MIRROR_ATTEMPT_TIMEOUT_MS
        }
        var attempted = 0
        for (baseUrl in candidateMirrors()) {
            if (mirrorHealth.isDead(baseUrl)) continue
            attempted++
            try {
                val rows = withTimeout(probeTimeout) { fetchMirrorRows(baseUrl) }
                if (rows.isNotEmpty()) {
                    mirrorHealth.markAlive(baseUrl)
                    closeOnSuccess("mirror_probe_ok ${baseUrl.trimEnd('/')}")
                    return true
                }
            } catch (exc: CancellationException) {
                if (exc !is TimeoutCancellationException) throw exc
                mirrorHealth.recordFailure(baseUrl)
                Log.d(TAG, "Mirror probe timeout on $baseUrl")
            } catch (exc: Exception) {
                mirrorHealth.recordFailure(baseUrl)
                Log.d(TAG, "Mirror probe failed on $baseUrl: ${exc.message}")
            }
        }
        if (attempted > 0) {
            val backoff = outageBreaker.strike()
            recordHealingAction(
                "upstream_outage_open mirror_probe_all_failed backoffMs=$backoff opens=${outageBreaker.openCount()}",
            )
            requestDomainRelayRefresh()
        }
        return false
    }

    /** Singleflight background mirror probe (confirmation before any lockout strike). */
    fun requestMirrorProbe(reason: String) {
        if (!mirrorProbeInFlight.compareAndSet(false, true)) return
        recordHealingAction("mirror_probe_requested $reason")
        scope.launch {
            try {
                probeMirrors()
            } finally {
                mirrorProbeInFlight.set(false)
            }
        }
    }

    suspend fun runCanaryProbes(): CanarySnapshot {
        val now = System.currentTimeMillis()
        var goodOk = 0
        for (channelId in GatewayConfig.CANARY_GOOD_CHANNEL_IDS) {
            val ok = runCatching {
                withTimeout(GatewayConfig.OUTAGE_PROBE_TIMEOUT_MS) { resolveCanary(channelId) }
            }.isSuccess
            if (ok) goodOk++
        }
        var badExpectedFail = 0
        for (channelId in GatewayConfig.CANARY_BAD_CHANNEL_IDS) {
            // Unknown ids are rejected before any mirror fetch (404) — never a mirror strike.
            val failed = runCatching {
                withTimeout(GatewayConfig.OUTAGE_PROBE_TIMEOUT_MS) { resolveCanary(channelId) }
            }.isFailure
            if (failed) badExpectedFail++
        }
        val snapshot = CanarySnapshot(
            goodOk = goodOk,
            goodTotal = GatewayConfig.CANARY_GOOD_CHANNEL_IDS.size,
            badExpectedFail = badExpectedFail,
            badTotal = GatewayConfig.CANARY_BAD_CHANNEL_IDS.size,
            lastProbeMs = now,
        )
        lastCanarySnapshot = snapshot
        recordHealingAction(
            "canary_probe good=$goodOk/${snapshot.goodTotal} bad_fail=$badExpectedFail/${snapshot.badTotal}",
        )
        if (goodOk > 0) closeOnSuccess("canary_ok")
        return snapshot
    }

    /** Domain-relay refresh + runtime-tune pull (watchdog cadence). */
    suspend fun runMaintenanceTick(force: Boolean) {
        val now = System.currentTimeMillis()
        if (!force && lastMaintenanceMs > 0L && now - lastMaintenanceMs < GatewayConfig.WATCHDOG_INTERVAL_MS) {
            return
        }
        lastMaintenanceMs = now
        val app = appContext as? GatewayApp
        if (app != null) {
            runCatching { app.domainRelayManager.refreshOnOutage() }
                .onSuccess { recordHealingAction("maintenance_domain_relay") }
            runCatching { app.runtimeTuneManager.refresh(reason = "watchdog") }
                .onSuccess { recordHealingAction("maintenance_runtime_tune") }
        }
        recordHealingAction("maintenance_tick breaker=${outageBreaker.stateLabel()}")
    }

    fun requestDomainRelayRefresh() {
        val app = appContext as? GatewayApp ?: return
        scope.launch {
            runCatching { app.domainRelayManager.refreshOnOutage() }
        }
    }

    fun closeOnSuccess(reason: String) {
        if (outageBreaker.recordSuccess()) {
            recordHealingAction("upstream_outage_closed $reason")
        }
    }

    companion object {
        private const val TAG = "DaddyLiveClient"
    }
}
