package com.thothassistant.stepdaddy.gateway.turnstile

import android.content.Context
import android.util.Log
import com.thothassistant.stepdaddy.gateway.upstream.DembedChallenge
import com.thothassistant.stepdaddy.gateway.upstream.DembedProofSigner
import com.thothassistant.stepdaddy.gateway.upstream.GatewayConfig
import com.thothassistant.stepdaddy.gateway.upstream.PageTicket
import com.thothassistant.stepdaddy.gateway.upstream.PageTicketClient
import com.thothassistant.stepdaddy.gateway.upstream.TurnstileHandshakeException
import com.thothassistant.stepdaddy.gateway.upstream.TurnstileTicket
import com.thothassistant.stepdaddy.gateway.upstream.TurnstileTicketProvider
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/**
 * In-gateway Cloudflare Turnstile solver: a hidden WebView on an app-private virtual
 * display (see [HeadlessTurnstileSession]). Never draws over other apps, never loads the
 * dembed player page, never requests SYSTEM_ALERT_WINDOW.
 *
 * - At most one solve at a time ([mutex]); hard timeout [solveTimeoutMs]; concurrent
 *   callers coalesce onto the in-flight solve's ticket.
 * - Redeems the dembed page ticket inside the page (WebView cookies/UA); if the in-page
 *   fetch is blocked, falls back to an HTTP redeem carrying the WebView CookieManager cookies.
 * - After [maxFailures] consecutive failures, pauses for [pauseMs] so a hard CF challenge
 *   cannot burn CPU/heap on every zap.
 */
class HeadlessTurnstileTicketProvider(
    context: Context,
    private val httpRedeem: PageTicketClient,
    private val solveTimeoutMs: Long = GatewayConfig.TURNSTILE_SOLVE_TIMEOUT_MS,
    private val maxFailures: Int = GatewayConfig.HEADLESS_TURNSTILE_MAX_FAILURES,
    private val pauseMs: Long = GatewayConfig.HEADLESS_TURNSTILE_PAUSE_MS,
) : TurnstileTicketProvider {
    private val appContext = context.applicationContext
    private val mutex = Mutex()
    private val consecutiveFailures = AtomicInteger(0)
    private val pausedUntilMs = AtomicLong(0L)

    @Volatile
    private var lastIssued: IssuedTicket? = null

    override suspend fun obtain(siteKey: String, pageUrl: String): TurnstileTicket {
        val outcome = withSolverLock { solve(siteKey, pageUrl, redeem = null) }
        return TurnstileTicket(outcome.token, cookies = outcome.cookies, userAgent = outcome.userAgent)
    }

    /**
     * Concurrent callers wait for the in-flight solve and reuse the ticket it issued (only a
     * ticket minted after this caller started waiting — a rejected older ticket is never
     * handed back).
     */
    override suspend fun obtainPageTicket(challenge: DembedChallenge, pageUrl: String): PageTicket {
        val waitStartedMs = System.currentTimeMillis()
        val origin = originOf(pageUrl)
        return withSolverLock {
            lastIssued?.takeIf { it.origin == origin && it.issuedAtMs >= waitStartedMs }?.let {
                Log.i(TAG, "turnstile_ticket_coalesced channel=${challenge.channel}")
                return@withSolverLock it.ticket
            }
            redeemPageTicket(challenge, pageUrl).also {
                lastIssued = IssuedTicket(origin, it, System.currentTimeMillis())
            }
        }
    }

    private suspend fun redeemPageTicket(challenge: DembedChallenge, pageUrl: String): PageTicket {
        val proof = DembedProofSigner.sign(challenge.channel, challenge.n, challenge.e)
        val outcome = solve(challenge.siteKey, pageUrl, TurnstileHarnessHtml.Redeem(challenge, proof))
        val body = outcome.redeemBody
        if (body == null) {
            // In-page fetch blocked (CORS/network) — redeem over HTTP with the WebView's cookie jar.
            Log.i(TAG, "in-page redeem unavailable (${outcome.redeemError}); HTTP redeem with cookies=${outcome.cookies.size}")
            return httpRedeem.redeem(
                pageUrl,
                challenge,
                TurnstileTicket(outcome.token, cookies = outcome.cookies, userAgent = outcome.userAgent),
            )
        }
        if (outcome.redeemStatus !in 200..299) {
            throw TurnstileHandshakeException("page_ticket_http_${outcome.redeemStatus}")
        }
        val ticket = parseTicket(body)
        if (ticket.isBlank()) throw TurnstileHandshakeException("page_ticket_missing")
        return PageTicket(ticket, cookies = outcome.cookies, userAgent = outcome.userAgent)
    }

    /** Max 1 concurrent solve; others wait (bounded) instead of failing `turnstile_busy`. */
    private suspend fun <T> withSolverLock(block: suspend () -> T): T {
        val acquired = withTimeoutOrNull(solveTimeoutMs) { mutex.lock() } != null
        if (!acquired) throw TurnstileHandshakeException("turnstile_busy")
        try {
            return block()
        } finally {
            mutex.unlock()
        }
    }

    /** Caller must hold [mutex]. */
    private suspend fun solve(
        siteKey: String,
        pageUrl: String,
        redeem: TurnstileHarnessHtml.Redeem?,
    ): Outcome {
        val now = System.currentTimeMillis()
        val pausedUntil = pausedUntilMs.get()
        if (now < pausedUntil) {
            throw TurnstileHandshakeException("turnstile_solver_paused remainingMs=${pausedUntil - now}")
        }
        val t0 = System.currentTimeMillis()
        try {
            val outcome = try {
                withTimeout(solveTimeoutMs) { runSession(siteKey, pageUrl, redeem) }
            } catch (exc: TimeoutCancellationException) {
                throw TurnstileHandshakeException("turnstile_webview_timeout")
            }
            consecutiveFailures.set(0)
            Log.i(
                TAG,
                "turnstile_token_obtained ms=${System.currentTimeMillis() - t0} tokenLen=${outcome.token.length} " +
                    "cookies=${outcome.cookies.size} redeemStatus=${outcome.redeemStatus} surface=${outcome.surface}",
            )
            return outcome
        } catch (exc: TurnstileHandshakeException) {
            val fails = consecutiveFailures.incrementAndGet()
            if (fails >= maxFailures) {
                pausedUntilMs.set(System.currentTimeMillis() + pauseMs)
                consecutiveFailures.set(0)
                Log.w(TAG, "solver paused ${pauseMs}ms after $fails consecutive failures")
            }
            Log.w(TAG, "turnstile_solve_failed ms=${System.currentTimeMillis() - t0} reason=${exc.message} fails=$fails")
            throw exc
        }
    }

    private suspend fun runSession(
        siteKey: String,
        pageUrl: String,
        redeem: TurnstileHarnessHtml.Redeem?,
    ): Outcome = withContext(Dispatchers.Main) {
        suspendCancellableCoroutine { cont ->
            var session: HeadlessTurnstileSession? = null
            fun finish(result: Result<Outcome>) {
                val s = session ?: return
                session = null
                val surface = s.surfaceMode
                s.destroy()
                if (!cont.isActive) return
                result.fold(
                    onSuccess = { cont.resume(it.copy(surface = surface)) },
                    onFailure = { cont.resumeWithException(it) },
                )
            }
            val listener = object : HeadlessTurnstileSession.Listener {
                override fun onToken(token: String, cookies: Map<String, String>, userAgent: String) {
                    finish(Result.success(Outcome(token, cookies, userAgent)))
                }

                override fun onRedeem(status: Int, body: String, token: String, cookies: Map<String, String>, userAgent: String) {
                    finish(Result.success(Outcome(token, cookies, userAgent, redeemStatus = status, redeemBody = body)))
                }

                override fun onRedeemError(message: String, token: String, cookies: Map<String, String>, userAgent: String) {
                    finish(Result.success(Outcome(token, cookies, userAgent, redeemError = message)))
                }

                override fun onError(message: String) {
                    finish(Result.failure(TurnstileHandshakeException("turnstile_widget_${message.take(60)}")))
                }
            }
            val created = HeadlessTurnstileSession(appContext, listener)
            session = created
            cont.invokeOnCancellation {
                android.os.Handler(android.os.Looper.getMainLooper()).post {
                    session?.destroy()
                    session = null
                }
            }
            try {
                created.start(TurnstileHarnessHtml.build(siteKey, pageUrl, redeem), pageUrl)
            } catch (exc: Exception) {
                finish(Result.failure(TurnstileHandshakeException("turnstile_webview_init_${exc.javaClass.simpleName}")))
            }
        }
    }

    private fun parseTicket(body: String): String {
        val trimmed = body.trim()
        if (!trimmed.startsWith("{")) return trimmed
        val json = runCatching { JSONObject(trimmed) }.getOrNull() ?: return ""
        return json.optString("ticket").ifBlank { json.optString("token") }
    }

    private fun originOf(pageUrl: String): String =
        runCatching { java.net.URI(pageUrl).let { "${it.scheme}://${it.host}" } }.getOrDefault(pageUrl)

    private data class IssuedTicket(val origin: String, val ticket: PageTicket, val issuedAtMs: Long)

    private data class Outcome(
        val token: String,
        val cookies: Map<String, String>,
        val userAgent: String,
        val redeemStatus: Int = 0,
        val redeemBody: String? = null,
        val redeemError: String? = null,
        val surface: String = "",
    )

    companion object {
        private const val TAG = "HeadlessTurnstile"

        /** False when no WebView implementation is installed/enabled (some TV builds). */
        fun isSupported(context: Context): Boolean = runCatching {
            android.os.Build.VERSION.SDK_INT < android.os.Build.VERSION_CODES.O ||
                android.webkit.WebView.getCurrentWebViewPackage() != null
        }.getOrDefault(false)
    }
}
