package com.thothassistant.stepdaddy.gateway.upstream

import okhttp3.HttpUrl.Companion.toHttpUrl
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DaddyLiveErrorClassifierTest {
    @Test
    fun playlistToken403DoesNotMarkMirrorDead() {
        val exc = HttpStatusException(
            403,
            "https://edge.wedd48c.top/api/playlist-token?slug=premium51".toHttpUrl(),
        )
        assertTrue(DaddyLiveErrorClassifier.isCdnFetchError(exc))
        assertTrue(DaddyLiveErrorClassifier.isChannelSpecificError(exc))
        assertFalse(DaddyLiveErrorClassifier.shouldMarkMirrorDead(exc))
        assertEquals(DaddyLiveErrorClass.TOKEN_403, DaddyLiveErrorClassifier.classify(exc))
    }

    @Test
    fun edgeHostM3u8403IsChannelSpecific() {
        val exc = HttpStatusException(
            403,
            "https://edge.wedd48c.top/premium51/index.m3u8".toHttpUrl(),
        )
        assertTrue(DaddyLiveErrorClassifier.isPlayerCdnUrl(exc.url))
        assertFalse(DaddyLiveErrorClassifier.shouldMarkMirrorDead(exc))
        assertTrue(DaddyLiveErrorClassifier.isChannelSpecificError(exc))
        assertEquals(DaddyLiveErrorClass.TOKEN_403, DaddyLiveErrorClassifier.classify(exc))
    }

    @Test
    fun mirrorHost403StillMarksMirrorDead() {
        val exc = HttpStatusException(
            403,
            "https://dlhd.st/live/stream=51".toHttpUrl(),
        )
        assertFalse(DaddyLiveErrorClassifier.isPlayerCdnUrl(exc.url))
        assertTrue(DaddyLiveErrorClassifier.shouldMarkMirrorDead(exc))
        assertEquals(DaddyLiveErrorClass.MIRROR_DEAD, DaddyLiveErrorClassifier.classify(exc))
    }

    @Test
    fun busyAndTimeoutClassifiedSeparately() {
        assertEquals(
            DaddyLiveErrorClass.BUSY,
            DaddyLiveErrorClassifier.classify(IllegalStateException("upstream_busy")),
        )
        assertEquals(
            DaddyLiveErrorClass.TIMEOUT,
            DaddyLiveErrorClassifier.classify(IllegalStateException("upstream_timeout")),
        )
        assertEquals(
            DaddyLiveErrorClass.TIMEOUT,
            DaddyLiveErrorClassifier.classify(IllegalStateException("connect timed out")),
        )
        assertFalse(
            DaddyLiveErrorClassifier.shouldMarkMirrorDead(IllegalStateException("upstream_busy")),
        )
    }

    @Test
    fun turnstilePollTimeoutIsDistinctFromBusy() {
        val poll = TurnstileHandshakeException("turnstile_webview_poll_timeout")
        assertEquals(DaddyLiveErrorClass.TURNSTILE_TIMEOUT, DaddyLiveErrorClassifier.classify(poll))
        assertFalse(DaddyLiveErrorClassifier.shouldMarkMirrorDead(poll))
        assertTrue(DaddyLiveErrorClassifier.isTransientError(poll))
        assertEquals(504, DaddyLiveErrorClassifier.httpStatusFor(DaddyLiveErrorClass.TURNSTILE_TIMEOUT))

        assertEquals(
            DaddyLiveErrorClass.BUSY,
            DaddyLiveErrorClassifier.classify(IllegalStateException("upstream_busy")),
        )
        assertEquals(503, DaddyLiveErrorClassifier.httpStatusFor(DaddyLiveErrorClass.BUSY))
    }

    @Test
    fun turnstileBusyAndAuth403SplitCorrectly() {
        assertEquals(
            DaddyLiveErrorClass.TURNSTILE_TIMEOUT,
            DaddyLiveErrorClassifier.classify(TurnstileHandshakeException("turnstile_busy")),
        )
        assertEquals(
            DaddyLiveErrorClass.TOKEN_403,
            DaddyLiveErrorClassifier.classify(TurnstileHandshakeException("turnstile_token_empty")),
        )
        assertFalse(
            DaddyLiveErrorClassifier.shouldMarkMirrorDead(
                TurnstileHandshakeException("turnstile_webview_poll_timeout"),
            ),
        )
    }

    @Test
    fun busyActionsPreferSoftServeNotEscalate() {
        val actions = DaddyLiveErrorClassifier.recommendedActions(DaddyLiveErrorClass.BUSY)
        assertTrue(actions.contains(HealingAction.SOFT_SERVE_STALE))
        assertFalse(actions.contains(HealingAction.ESCALATE_OUTAGE))
        assertFalse(actions.contains(HealingAction.REFRESH_TURNSTILE))
    }
}
