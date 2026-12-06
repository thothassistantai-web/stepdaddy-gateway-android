package com.thothassistant.stepdaddy.gateway.upstream

import com.thothassistant.stepdaddy.gateway.model.UpstreamManifest
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Walks DaddyLive mirrors for one channel. Books every failure through
 * [MirrorFailureVerdict] so Turnstile / channel-specific misses never strike mirrors.
 *
 * Each attempt runs detached in [scope] (the reserved m3u8 fetch is NonCancellable, so a
 * structured child would pin the caller until it finished).
 */
class MirrorManifestFetcher(
    private val scope: CoroutineScope,
    private val mirrorHealth: MirrorHealthRegistry,
    private val channelMirrorCooldowns: ChannelMirrorCooldowns,
    private val turnstileCooldowns: TurnstileChannelCooldowns,
    private val fetchFromMirror: suspend (channelId: String, baseUrl: String) -> UpstreamManifest,
    private val onMirrorSuccess: suspend (channelId: String, baseUrl: String, manifest: UpstreamManifest, latencyMs: Long) -> Unit,
    private val onMirrorFailure: (baseUrl: String) -> Unit = {},
    private val mirrorAttemptTimeoutMs: () -> Long = { GatewayConfig.MIRROR_ATTEMPT_TIMEOUT_MS },
    private val streamFetchTimeoutMs: () -> Long = { GatewayConfig.STREAM_FETCH_TIMEOUT_MS },
    private val turnstileExtensionMs: () -> Long = { GatewayConfig.TURNSTILE_ATTEMPT_EXTENSION_MS },
    private val hubExtensionMs: () -> Long = { GatewayConfig.HUB_PAGE_TIMEOUT_MS + GatewayConfig.M3U8_FETCH_TIMEOUT_MS },
    private val log: (String) -> Unit = {},
) {
    /**
     * @param mirrors candidate mirrors (blocked hosts already removed), fastest first.
     * @throws TurnstileHandshakeException when the dembed handshake failed (channel cooldown armed).
     * @throws MirrorsUnreachableException when every attempted mirror failed at mirror level.
     */
    suspend fun fetchSerial(
        channelId: String,
        mirrors: List<String>,
        startedAtMs: Long,
    ): UpstreamManifest {
        val allowSolve = !BackgroundResolve.isActive()
        var lastError: Exception? = null
        var attempted = 0
        var mirrorFailures = 0
        val eligible = mirrors.filter { isEligible(channelId, it) }
        // All mirrors cooling: let ONE half-open attempt through on the soonest-retry mirror
        // instead of an instant all-channel failure.
        val walk = eligible.ifEmpty {
            val healthyForChannel = mirrors.filterNot {
                mirrorHealth.isDead(it) || channelMirrorCooldowns.isCoolingDown(channelId, it)
            }
            listOfNotNull(mirrorHealth.soonestRetry(healthyForChannel))
                .also { if (it.isNotEmpty()) log("mirror half-open probe channel=$channelId mirror=${it.first()}") }
        }
        for (baseUrl in walk) {
            val remaining = streamFetchTimeoutMs() - (System.currentTimeMillis() - startedAtMs)
            if (remaining <= 500L) break
            val budget = minOf(mirrorAttemptTimeoutMs(), remaining)
            attempted++
            val signal = TurnstileAttemptSignal(allowSolve = allowSolve)
            val t0 = System.nanoTime()
            try {
                val manifest = runAttempt(channelId, baseUrl, budget, remaining, signal)
                onMirrorSuccess(channelId, baseUrl, manifest, (System.nanoTime() - t0) / 1_000_000L)
                return manifest
            } catch (exc: CancellationException) {
                // Caller (route withTimeout) cancelled us — not this mirror's fault.
                if (exc !is TimeoutCancellationException || !currentCoroutineContext().isActive) throw exc
                lastError = exc
                if (book(channelId, baseUrl, exc, signal)) mirrorFailures++
            } catch (exc: Exception) {
                lastError = exc
                if (book(channelId, baseUrl, exc, signal)) mirrorFailures++
            }
        }
        if (attempted > 0 && mirrorFailures == attempted) {
            throw MirrorsUnreachableException(channelId, attempted)
        }
        throw lastError ?: IllegalStateException("No mirrors available for channel $channelId")
    }

    /** True when the failure struck the mirror. Throws for Turnstile (stop the walk). */
    private fun book(
        channelId: String,
        baseUrl: String,
        exc: Exception,
        signal: TurnstileAttemptSignal,
    ): Boolean {
        return when (MirrorFailureVerdict.of(exc, signal)) {
            MirrorFailureVerdict.TURNSTILE -> {
                val reason = MirrorFailureVerdict.turnstileReason(exc, signal)
                // Solver contention is not a channel fault — no cooldown, just fail this attempt.
                val noChannelFault = reason.startsWith("turnstile_busy") ||
                    reason.startsWith(BackgroundResolve.DEFERRED_REASON)
                val window = if (noChannelFault) 0L else turnstileCooldowns.record(channelId)
                log("turnstile-fail channel=$channelId mirror=${baseUrl.trimEnd('/')} reason=$reason cooldownMs=$window (no mirror strike)")
                // Every mirror funnels into the same dembed gate — walking on only burns budget.
                throw TurnstileHandshakeException(reason)
            }
            MirrorFailureVerdict.CHANNEL_SPECIFIC -> {
                channelMirrorCooldowns.recordFailure(channelId, baseUrl)
                log("channel-specific failure channel=$channelId mirror=${baseUrl.trimEnd('/')}: ${exc.message}")
                false
            }
            MirrorFailureVerdict.MIRROR_FAILURE -> {
                val backoff = mirrorHealth.recordFailure(baseUrl)
                onMirrorFailure(baseUrl)
                log("breaker-open mirror=${baseUrl.trimEnd('/')} backoffMs=$backoff channel=$channelId: ${exc.message}")
                true
            }
            MirrorFailureVerdict.OTHER -> {
                log("non-mirror failure channel=$channelId mirror=${baseUrl.trimEnd('/')}: ${exc.message}")
                false
            }
        }
    }

    private fun isEligible(channelId: String, baseUrl: String): Boolean =
        !mirrorHealth.isDead(baseUrl) &&
            !mirrorHealth.isCoolingDown(baseUrl) &&
            !channelMirrorCooldowns.isCoolingDown(channelId, baseUrl)

    /**
     * Mirror budget covers watch HTML + hubs. When the attempt is already inside the
     * Turnstile handshake at the deadline, extend (bounded by the overall resolve budget)
     * instead of booking a false "Mirror timeout".
     */
    private suspend fun runAttempt(
        channelId: String,
        baseUrl: String,
        budgetMs: Long,
        remainingMs: Long,
        signal: TurnstileAttemptSignal,
    ): UpstreamManifest {
        val job: Deferred<UpstreamManifest> = scope.async(signal) { fetchFromMirror(channelId, baseUrl) }
        try {
            withTimeoutOrNull(budgetMs) { job.await() }?.let { return it }
            var spent = budgetMs
            if (signal.mirrorResponded && !signal.involvedTurnstile) {
                // Mirror already served its watch page; give the hub / reserved m3u8 GET a
                // bounded extension instead of striking a healthy mirror.
                val extension = minOf(hubExtensionMs(), (remainingMs - spent).coerceAtLeast(0L))
                if (extension > 0L) {
                    withTimeoutOrNull(extension) { job.await() }?.let { return it }
                    spent += extension
                }
            }
            if (signal.handshakeStarted && signal.failureReason == null) {
                val extension = minOf(turnstileExtensionMs(), (remainingMs - spent).coerceAtLeast(0L))
                if (extension > 0L) {
                    log("mirror budget hit during turnstile; extending ${extension}ms channel=$channelId")
                    withTimeoutOrNull(extension) { job.await() }?.let { return it }
                }
            }
            job.cancel()
            if (signal.involvedTurnstile) {
                throw TurnstileHandshakeException(signal.failureReason ?: "turnstile_timeout")
            }
            if (signal.mirrorResponded) throw ChannelHubTimeoutException(channelId, baseUrl)
            throw MirrorAttemptTimeoutException(baseUrl, budgetMs)
        } catch (exc: CancellationException) {
            job.cancel()
            throw exc
        }
    }

    /** Optional two-mirror hedge (runtime-tune `hedgedMirrorRaceEnabled`, off by default). */
    suspend fun tryHedgedRace(
        channelId: String,
        mirrors: List<String>,
        raceBudgetMs: Long,
    ): UpstreamManifest? {
        if (raceBudgetMs <= 500L) return null
        val allowSolve = !BackgroundResolve.isActive()
        val eligible = mirrors.filter { isEligible(channelId, it) }.take(2)
        if (eligible.size < 2) return null
        val winner = CompletableDeferred<UpstreamManifest>()
        val jobs = eligible.map { baseUrl ->
            val signal = TurnstileAttemptSignal(allowSolve = allowSolve)
            scope.async(signal) {
                val t0 = System.nanoTime()
                try {
                    val manifest = fetchFromMirror(channelId, baseUrl)
                    onMirrorSuccess(channelId, baseUrl, manifest, (System.nanoTime() - t0) / 1_000_000L)
                    winner.complete(manifest)
                } catch (exc: CancellationException) {
                    throw exc
                } catch (exc: Exception) {
                    runCatching { book(channelId, baseUrl, exc, signal) }
                }
            }
        }
        val result = withTimeoutOrNull(raceBudgetMs) { runCatching { winner.await() }.getOrNull() }
        jobs.forEach { it.cancel() }
        return result
    }
}
