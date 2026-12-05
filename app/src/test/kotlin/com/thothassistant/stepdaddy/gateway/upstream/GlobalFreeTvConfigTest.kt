package com.thothassistant.stepdaddy.gateway.upstream

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class GlobalFreeTvConfigTest {
    @Test
    fun `channels and streams urls`() {
        assertTrue(GlobalFreeTvConfig.channelsUrl(1).startsWith(GlobalFreeTvConfig.API_BASE_URL))
        assertTrue(GlobalFreeTvConfig.streamsUrl("CNN.us").contains("CNN.us"))
    }

    @Test
    fun `playable http filter skips youtube`() {
        assertTrue(GlobalFreeTvConfig.isPlayableHttpStream("https://cdn.example/playlist.m3u8"))
        assertFalse(GlobalFreeTvConfig.isPlayableHttpStream("https://www.youtube.com/watch?v=abc"))
        assertFalse(GlobalFreeTvConfig.isPlayableHttpStream("rtmp://x"))
    }

    @Test
    fun `country tag`() {
        assertEquals("#us", GlobalFreeTvConfig.countryTag("US"))
        assertEquals("#international", GlobalFreeTvConfig.countryTag(null))
    }
}
