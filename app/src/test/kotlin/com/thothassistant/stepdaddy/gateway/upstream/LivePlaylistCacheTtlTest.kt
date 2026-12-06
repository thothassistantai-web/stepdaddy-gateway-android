package com.thothassistant.stepdaddy.gateway.upstream

import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Live HLS media playlists must not be cached across the CDN segment sliding window.
 * A prior 60s/120s TTL caused sticky `/vod-content` 502s (upstream 404) while
 * `/tivimate-stream` still returned 200 with a frozen MEDIA-SEQUENCE.
 */
class LivePlaylistCacheTtlTest {
    @Test
    fun streamCacheTtlStaysUnderSegmentWindow() {
        // Live media playlists use the short LIVE TTL (targetduration ≈ 4s);
        // masters / VOD (runtime-tune v18) may coalesce for ~20–30s.
        assertTrue(GatewayConfig.LIVE_PLAYLIST_CACHE_TTL_MS <= 5_000L)
        assertTrue(GatewayConfig.STREAM_CACHE_TTL_MS in 5_000L..30_000L)
        assertTrue(GatewayConfig.UPSTREAM_CACHE_TTL_MS <= 30_000L)
        // Mid-play timeout fallback needs ~45s so one slow mirror walk does not 504.
        assertTrue(GatewayConfig.STALE_STREAM_TTL_MS <= 60_000L)
        assertTrue(GatewayConfig.UPSTREAM_STALE_TTL_MS <= 60_000L)
        assertTrue(GatewayConfig.STALE_STREAM_TTL_MS >= 30_000L)
    }

    @Test
    fun masterBindTtlAllowsMidPlayRefreshWithoutHubWalk() {
        // Binding must outlive many playlist polls so we re-GET CDN m3u8, not tiestep.
        assertTrue(GatewayConfig.UPSTREAM_MASTER_BIND_TTL_MS >= 60_000L)
        assertTrue(GatewayConfig.UPSTREAM_MASTER_BIND_TTL_MS > GatewayConfig.UPSTREAM_CACHE_TTL_MS)
    }

    @Test
    fun softServeCoversPlaylistPollWithoutBlocking() {
        assertTrue(GatewayConfig.LIVE_SOFT_SERVE_MS >= GatewayConfig.STREAM_CACHE_TTL_MS)
        // Cover ≥ one mirror attempt timeout so polls soft-serve during slow CDN refresh.
        assertTrue(GatewayConfig.LIVE_SOFT_SERVE_MS >= 10_000L)
        assertTrue(GatewayConfig.LIVE_SOFT_SERVE_MS <= 20_000L)
    }

    @Test
    fun outageGraceStillAllowsLongerStaleServe() {
        assertTrue(GatewayConfig.OUTAGE_STALE_GRACE_TTL_MS >= 60_000L)
    }
}
