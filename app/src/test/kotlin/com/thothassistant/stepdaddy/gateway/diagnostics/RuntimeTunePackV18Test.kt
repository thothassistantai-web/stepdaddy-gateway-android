package com.thothassistant.stepdaddy.gateway.diagnostics

import com.thothassistant.stepdaddy.gateway.upstream.GatewayConfig
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/** Shipped runtime-tune pack and code defaults must agree (fresh installs behave like tuned ones). */
class RuntimeTunePackV18Test {
    private val json = Json { ignoreUnknownKeys = true }

    private fun loadPack(): RuntimeTunePack {
        val file = listOf(File("../release/runtime-tune.json"), File("release/runtime-tune.json"))
            .first { it.isFile }
        return json.decodeFromString(RuntimeTunePack.serializer(), file.readText())
    }

    @Test
    fun packIsV18AndMatchesCodeDefaults() {
        val pack = loadPack()
        assertTrue(pack.version >= 18)
        val t = pack.tune
        assertEquals(GatewayConfig.DEFAULT_STREAM_CACHE_TTL_MS, t.streamCacheTtlMs)
        assertEquals(GatewayConfig.DEFAULT_UPSTREAM_CACHE_TTL_MS, t.upstreamCacheTtlMs)
        assertEquals(GatewayConfig.DEFAULT_LIVE_PLAYLIST_CACHE_TTL_MS, t.livePlaylistCacheTtlMs)
        assertEquals(GatewayConfig.DEFAULT_UPSTREAM_FETCH_MAX_CONCURRENT, t.upstreamFetchMaxConcurrent)
        assertEquals(GatewayConfig.DEFAULT_MIRROR_ATTEMPT_TIMEOUT_MS, t.mirrorAttemptTimeoutMs)
        assertEquals(GatewayConfig.DEFAULT_STREAM_FETCH_TIMEOUT_MS, t.streamFetchTimeoutMs)
        assertEquals(GatewayConfig.DEFAULT_HEDGED_MIRROR_RACE_ENABLED, t.hedgedMirrorRaceEnabled)
        assertEquals(GatewayConfig.DEFAULT_OUTAGE_BREAKER_BASE_MS, t.outageBreakerBaseMs)
        assertEquals(GatewayConfig.DEFAULT_OUTAGE_BREAKER_MAX_MS, t.outageBreakerMaxMs)
        assertEquals(GatewayConfig.DEFAULT_TURNSTILE_CHANNEL_COOLDOWN_MS, t.turnstileChannelCooldownMs)
    }

    @Test
    fun packTargetsAreInRange() {
        val t = loadPack().tune
        assertTrue(t.streamCacheTtlMs!! in 20_000L..30_000L)
        assertTrue(t.upstreamFetchMaxConcurrent!! in 4..5)
        assertTrue(t.mirrorAttemptTimeoutMs!! <= 10_000L)
        assertEquals(false, t.hedgedMirrorRaceEnabled)
        assertTrue(t.outageBreakerMaxMs!! <= 60_000L)
    }

    @Test
    fun outageBreakerPatchIsClampedToSixtySecondCap() {
        RuntimeTuneRuntime.clear()
        val effective = RuntimeTuneRuntime.applyPatch(
            RuntimeTuneValues(
                outageBreakerBaseMs = 500_000L,
                outageBreakerMaxMs = 600_000L,
                turnstileChannelCooldownMs = 1L,
            ),
        )
        assertEquals(60_000L, effective.outageBreakerMaxMs)
        assertTrue(effective.outageBreakerBaseMs <= 60_000L)
        assertEquals(10_000L, effective.turnstileChannelCooldownMs)
        RuntimeTuneRuntime.clear()
    }
}
