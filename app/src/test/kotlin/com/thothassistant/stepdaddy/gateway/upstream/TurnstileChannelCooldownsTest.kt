package com.thothassistant.stepdaddy.gateway.upstream

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class TurnstileChannelCooldownsTest {
    private var now = 5_000L

    @Test
    fun cooldownIsPerChannelAndExpires() {
        val c = TurnstileChannelCooldowns(cooldownMs = { 90_000L }, clock = { now })
        assertEquals(90_000L, c.record("52"))
        assertTrue(c.isCoolingDown("52"))
        assertFalse(c.isCoolingDown("51"))
        assertEquals(1, c.activeCount())
        now += 90_001L
        assertFalse(c.isCoolingDown("52"))
        assertEquals(0, c.activeCount())
    }

    @Test
    fun clearRemovesCooldown() {
        val c = TurnstileChannelCooldowns(cooldownMs = { 60_000L }, clock = { now })
        c.record("44")
        c.clear("44")
        assertFalse(c.isCoolingDown("44"))
    }

    @Test
    fun defaultWindowIsWithinSixtyToOneTwentySeconds() {
        assertTrue(GatewayConfig.DEFAULT_TURNSTILE_CHANNEL_COOLDOWN_MS in 60_000L..120_000L)
    }
}
