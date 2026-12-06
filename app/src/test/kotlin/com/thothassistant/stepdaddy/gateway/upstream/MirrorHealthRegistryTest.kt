package com.thothassistant.stepdaddy.gateway.upstream

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class MirrorHealthRegistryTest {
    private var now = 0L

    @Test
    fun backoffIsCappedAndMarkAliveResets() {
        val r = MirrorHealthRegistry(
            baseMs = { 5_000L },
            maxMs = { 60_000L },
            deadTtlMs = 120_000L,
            clock = { now },
        )
        repeat(12) { assertTrue(r.recordFailure("https://dlhd.pk/") <= 60_000L) }
        assertTrue(r.isCoolingDown("https://dlhd.pk"))
        assertFalse(r.isDead("https://dlhd.pk"))
        r.markAlive("https://dlhd.pk")
        assertFalse(r.isCoolingDown("https://dlhd.pk"))
        assertEquals(0, r.failureCount("https://dlhd.pk"))
    }

    @Test
    fun soonestRetryPicksMirrorWhoseCooldownEndsFirst() {
        val r = MirrorHealthRegistry(baseMs = { 5_000L }, maxMs = { 60_000L }, clock = { now })
        r.recordFailure("https://a")
        r.recordFailure("https://a")
        r.recordFailure("https://b")
        assertEquals("https://b", r.soonestRetry(listOf("https://a", "https://b")))
    }
}
