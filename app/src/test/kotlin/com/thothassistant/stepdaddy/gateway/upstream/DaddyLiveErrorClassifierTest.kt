package com.thothassistant.stepdaddy.gateway.upstream

import okhttp3.HttpUrl.Companion.toHttpUrl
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
    }

    @Test
    fun mirrorHost403StillMarksMirrorDead() {
        val exc = HttpStatusException(
            403,
            "https://dlhd.st/live/stream=51".toHttpUrl(),
        )
        assertFalse(DaddyLiveErrorClassifier.isPlayerCdnUrl(exc.url))
        assertTrue(DaddyLiveErrorClassifier.shouldMarkMirrorDead(exc))
    }
}
