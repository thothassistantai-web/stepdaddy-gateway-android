package com.thothassistant.stepdaddy.gateway.upstream

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class StreamZapPrewarmTest {
    @Test
    fun neighborIdsSkipsNonNumericAndZero() {
        assertTrue(StreamZapPrewarm.neighborIds("abc").isEmpty())
        assertTrue(StreamZapPrewarm.neighborIds("0").isEmpty())
    }

    @Test
    fun neighborIdsReturnsAdjacentPositiveIds() {
        assertEquals(listOf("50", "52"), StreamZapPrewarm.neighborIds("51"))
        assertEquals(listOf("2"), StreamZapPrewarm.neighborIds("1"))
    }

    @Test
    fun litePrewarmIsSubsetOfFullAndCoversCommonZapTargets() {
        val lite = GatewayConfig.PREWARM_CHANNEL_IDS_LITE
        val full = GatewayConfig.PREWARM_CHANNEL_IDS
        assertTrue(lite.isNotEmpty())
        assertTrue(lite.size <= full.size)
        assertTrue(lite.contains("51"))
        assertTrue(lite.contains("333"))
    }
}
