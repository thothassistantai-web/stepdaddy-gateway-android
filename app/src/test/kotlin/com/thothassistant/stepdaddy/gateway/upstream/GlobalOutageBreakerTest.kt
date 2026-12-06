package com.thothassistant.stepdaddy.gateway.upstream

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class GlobalOutageBreakerTest {
    private var now = 1_000_000L
    private fun breaker() = GlobalOutageBreaker(
        baseMs = { 10_000L },
        maxMs = { 60_000L },
        clock = { now },
    )

    @Test
    fun backoffStartsAtBaseAndIsCappedAtSixtySeconds() {
        val b = breaker()
        assertEquals(10_000L, b.strike())
        assertEquals(20_000L, b.strike())
        assertEquals(40_000L, b.strike())
        repeat(20) { assertTrue(b.strike() <= 60_000L) }
        assertEquals(60_000L, b.lastBackoffMs())
        assertTrue(b.remainingMs() <= 60_000L)
    }

    @Test
    fun codeDefaultsAreCappedAtSixtySeconds() {
        assertEquals(10_000L, GatewayConfig.DEFAULT_OUTAGE_BREAKER_BASE_MS)
        assertEquals(60_000L, GatewayConfig.DEFAULT_OUTAGE_BREAKER_MAX_MS)
        assertTrue(GatewayConfig.OUTAGE_BREAKER_MAX_MS <= GatewayConfig.OUTAGE_BREAKER_HARD_CAP_MS)
        assertEquals(60_000L, GatewayConfig.OUTAGE_BREAKER_HARD_CAP_MS)
    }

    @Test
    fun admitsExactlyOneHalfOpenProbeAfterBackoff() {
        val b = breaker()
        b.strike()
        assertEquals(GlobalOutageBreaker.Admission.BLOCKED, b.admit())
        now += 10_001L
        assertEquals(GlobalOutageBreaker.State.HALF_OPEN, b.state())
        assertEquals(GlobalOutageBreaker.Admission.PROBE, b.admit())
        assertEquals(GlobalOutageBreaker.Admission.BLOCKED, b.admit())
        assertTrue(b.isLockedOut())
    }

    @Test
    fun halfOpenProbeSuccessClosesForAllChannels() {
        val b = breaker()
        b.strike()
        now += 10_001L
        assertEquals(GlobalOutageBreaker.Admission.PROBE, b.admit())
        assertTrue(b.recordSuccess())
        assertEquals(GlobalOutageBreaker.State.CLOSED, b.state())
        assertEquals(GlobalOutageBreaker.Admission.PASS, b.admit())
        assertEquals(0, b.openCount())
        // Backoff restarts from base after a close.
        assertEquals(10_000L, b.strike())
    }

    @Test
    fun halfOpenProbeFailureIncreasesBackoff() {
        val b = breaker()
        b.strike()
        now += 10_001L
        assertEquals(GlobalOutageBreaker.Admission.PROBE, b.admit())
        assertEquals(20_000L, b.recordProbeFailure())
        assertEquals(GlobalOutageBreaker.Admission.BLOCKED, b.admit())
    }

    @Test
    fun streamSuccessClosesImmediatelyWhileStillOpen() {
        val b = breaker()
        b.strike()
        b.strike()
        assertTrue(b.isLockedOut())
        assertTrue(b.recordSuccess())
        assertFalse(b.isLockedOut())
        assertEquals(GlobalOutageBreaker.Admission.PASS, b.admit())
    }

    @Test
    fun releasedProbeDoesNotStrikeAndAllowsNextProbe() {
        val b = breaker()
        b.strike()
        now += 10_001L
        assertEquals(GlobalOutageBreaker.Admission.PROBE, b.admit())
        b.releaseProbe()
        assertEquals(1, b.openCount())
        assertEquals(GlobalOutageBreaker.Admission.PROBE, b.admit())
    }

    @Test
    fun recordSuccessOnClosedBreakerReportsNoTransition() {
        assertFalse(breaker().recordSuccess())
    }
}
