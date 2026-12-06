package com.thothassistant.stepdaddy.gateway.upstream

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import kotlin.math.min

/**
 * Post-bind warmup: resolve stale-good + prewarm channels strictly one at a time with
 * exponential backoff. Never fans out across mirrors in parallel, never runs while a user
 * stream is open, and pauses while upstream slots / Turnstile / the global lockout are busy.
 */
class BootStreamWarmup(
    private val scope: CoroutineScope,
    private val resolve: suspend (channelId: String) -> Unit,
    private val isUserStreamActive: () -> Boolean = { UserStreamActivity.isActive() },
    private val isUpstreamBusy: () -> Boolean = { false },
    private val initialDelayMs: Long = GatewayConfig.BOOT_WARMUP_INITIAL_DELAY_MS,
    private val staggerMs: Long = GatewayConfig.BOOT_WARMUP_STAGGER_MS,
    private val maxBackoffMs: Long = GatewayConfig.BOOT_WARMUP_MAX_BACKOFF_MS,
    private val resolveTimeoutMs: Long = GatewayConfig.BOOT_WARMUP_RESOLVE_TIMEOUT_MS,
    private val log: (String) -> Unit = {},
    private val clock: () -> Long = System::currentTimeMillis,
) {
    @Volatile
    private var lastFinishedMs: Long = 0L

    @Volatile
    private var job: Job? = null

    @Volatile
    var lastSummary: String = "idle"
        private set

    /** Single walker: a second call while one is running is ignored. */
    fun start(channelIds: List<String>) {
        val ids = channelIds.map { it.trim() }.filter { it.isNotEmpty() }.distinct()
            .take(GatewayConfig.BOOT_WARMUP_MAX_CHANNELS)
        if (ids.isEmpty()) return
        if (job?.isActive == true) {
            log("warmup already running; ignoring duplicate start")
            return
        }
        if (lastFinishedMs > 0L && clock() - lastFinishedMs < RERUN_MIN_INTERVAL_MS) return
        job = scope.launch { run(ids) }
    }

    fun cancel() {
        job?.cancel()
        job = null
    }

    internal suspend fun run(ids: List<String>) {
        delay(initialDelayMs)
        var backoff = staggerMs
        var ok = 0
        var failed = 0
        var skipped = 0
        for (id in ids) {
            if (!currentCoroutineIsActive()) break
            // Yield to playback: wait (bounded) for the user stream / busy slots to clear.
            var waited = 0L
            while ((isUserStreamActive() || isUpstreamBusy()) && waited < maxBackoffMs) {
                delay(WAIT_POLL_MS)
                waited += WAIT_POLL_MS
            }
            if (isUserStreamActive()) {
                skipped++
                log("warmup skip channel=$id (user stream open)")
                continue
            }
            try {
                withTimeout(resolveTimeoutMs) { resolve(id) }
                ok++
                backoff = staggerMs
                log("warmup ok channel=$id")
            } catch (exc: CancellationException) {
                if (!currentCoroutineIsActive()) throw exc
                failed++
                backoff = min(backoff * 2, maxBackoffMs)
                log("warmup timeout channel=$id nextDelayMs=$backoff")
            } catch (exc: Exception) {
                failed++
                backoff = min(backoff * 2, maxBackoffMs)
                log("warmup fail channel=$id nextDelayMs=$backoff: ${exc.message}")
            }
            delay(backoff)
        }
        lastFinishedMs = clock()
        lastSummary = "ok=$ok failed=$failed skipped=$skipped of ${ids.size}"
        log("warmup done $lastSummary")
    }

    private suspend fun currentCoroutineIsActive(): Boolean =
        kotlinx.coroutines.currentCoroutineContext().isActive

    companion object {
        private const val WAIT_POLL_MS = 2_000L
        private const val RERUN_MIN_INTERVAL_MS = 300_000L
    }
}
