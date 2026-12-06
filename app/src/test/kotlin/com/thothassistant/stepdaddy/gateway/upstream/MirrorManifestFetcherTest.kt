package com.thothassistant.stepdaddy.gateway.upstream

import com.thothassistant.stepdaddy.gateway.model.UpstreamManifest
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.IOException

class MirrorManifestFetcherTest {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val mirrors = listOf("https://dlhd.pk", "https://dlhd.st", "https://thedaddy.pk")
    private val health = MirrorHealthRegistry(baseMs = { 5_000L }, maxMs = { 60_000L })
    private val turnstile = TurnstileChannelCooldowns(cooldownMs = { 90_000L })
    private val attempts = mutableListOf<String>()

    @After
    fun tearDown() = scope.cancel()

    private fun fetcher(
        attemptMs: Long = 2_000L,
        extensionMs: Long = 0L,
        fetch: suspend (String, String) -> UpstreamManifest,
    ) = MirrorManifestFetcher(
        scope = scope,
        mirrorHealth = health,
        channelMirrorCooldowns = ChannelMirrorCooldowns(),
        turnstileCooldowns = turnstile,
        fetchFromMirror = { id, base ->
            synchronized(attempts) { attempts += base }
            fetch(id, base)
        },
        onMirrorSuccess = { _, base, _, _ -> health.markAlive(base) },
        mirrorAttemptTimeoutMs = { attemptMs },
        streamFetchTimeoutMs = { 30_000L },
        turnstileExtensionMs = { extensionMs },
        hubExtensionMs = { 150L },
    )

    @Test
    fun turnstileFailureNeverStrikesMirrorAndArmsChannelCooldown() = runBlocking {
        val f = fetcher { _, _ -> throw TurnstileHandshakeException("turnstile_ticket_provider_unconfigured") }
        try {
            f.fetchSerial("52", mirrors, System.currentTimeMillis())
            fail("expected TurnstileHandshakeException")
        } catch (exc: TurnstileHandshakeException) {
            assertEquals("turnstile_ticket_provider_unconfigured", exc.message)
        }
        assertEquals("walk stops after the dembed gate fails", 1, attempts.size)
        mirrors.forEach { assertEquals(0, health.failureCount(it)) }
        assertFalse(health.hasFailures())
        assertTrue(turnstile.isCoolingDown("52"))
        assertFalse(turnstile.isCoolingDown("51"))
    }

    @Test
    fun timeoutWhileTurnstileSolvingIsNotAMirrorTimeout() = runBlocking {
        val f = fetcher(attemptMs = 200L, extensionMs = 200L) { _, _ ->
            TurnstileAttemptSignal.current()?.markStarted()
            delay(5_000L)
            error("unreachable")
        }
        try {
            f.fetchSerial("45", mirrors, System.currentTimeMillis())
            fail("expected TurnstileHandshakeException")
        } catch (exc: TurnstileHandshakeException) {
            assertEquals("turnstile_timeout", exc.message)
        }
        assertFalse(health.hasFailures())
        assertTrue(turnstile.isCoolingDown("45"))
    }

    @Test
    fun slowHubAfterWatchPageIsNotAMirrorStrike() = runBlocking {
        val f = fetcher(attemptMs = 150L) { _, _ ->
            TurnstileAttemptSignal.current()?.markMirrorResponded()
            delay(10_000L)
            error("unreachable")
        }
        try {
            f.fetchSerial("300", mirrors.take(1), System.currentTimeMillis())
            fail("expected ChannelHubTimeoutException")
        } catch (_: ChannelHubTimeoutException) {
        }
        assertFalse(health.hasFailures())
        assertFalse(turnstile.isCoolingDown("300"))
    }

    @Test
    fun allMirrorsFailingAtMirrorLevelThrowsUnreachable() = runBlocking {
        val f = fetcher { _, base -> throw IOException("Failed to connect to $base") }
        try {
            f.fetchSerial("44", mirrors, System.currentTimeMillis())
            fail("expected MirrorsUnreachableException")
        } catch (exc: MirrorsUnreachableException) {
            assertTrue(exc.message!!.contains("mirror_unreachable attempted=3"))
        }
        mirrors.forEach { assertEquals(1, health.failureCount(it)) }
        assertFalse(turnstile.isCoolingDown("44"))
    }

    @Test
    fun secondMirrorSucceedsAfterFirstFails() = runBlocking {
        val f = fetcher { _, base ->
            if (base == mirrors[0]) throw IOException("Failed to connect to $base")
            UpstreamManifest("#EXTM3U", "$base/master.m3u8", base)
        }
        val manifest = f.fetchSerial("51", mirrors, System.currentTimeMillis())
        assertEquals("${mirrors[1]}/master.m3u8", manifest.masterUrl)
        assertEquals(1, health.failureCount(mirrors[0]))
        assertEquals(0, health.failureCount(mirrors[1]))
    }

    @Test
    fun backgroundResolveCannotSolveAndArmsNoCooldown() = runBlocking {
        var sawAllowSolve: Boolean? = null
        val f = fetcher { _, _ ->
            sawAllowSolve = TurnstileAttemptSignal.current()?.allowSolve
            throw TurnstileHandshakeException(BackgroundResolve.DEFERRED_REASON)
        }
        try {
            withContext(BackgroundResolve) { f.fetchSerial("51", mirrors, System.currentTimeMillis()) }
            fail("expected TurnstileHandshakeException")
        } catch (_: TurnstileHandshakeException) {
        }
        assertEquals(false, sawAllowSolve)
        assertFalse(turnstile.isCoolingDown("51"))
        assertFalse(health.hasFailures())
    }

    @Test
    fun allMirrorsCoolingStillAdmitsOneHalfOpenAttempt() = runBlocking {
        mirrors.forEach { health.recordFailure(it) }
        val f = fetcher { _, base -> UpstreamManifest("#EXTM3U", "$base/m.m3u8", base) }
        f.fetchSerial("857", mirrors, System.currentTimeMillis())
        assertEquals(1, attempts.size)
    }
}
