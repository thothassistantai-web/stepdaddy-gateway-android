package com.thothassistant.stepdaddy.gateway.upstream

/**
 * Global Free TV public directory API (direct HLS / free-to-air style feeds).
 *
 * Catalog + streams: `https://api.globalfreetv.com`
 * Directory UI: `https://www.globalfreetv.com/channels`
 *
 * Used as DaddyLive fallback mirrors and unique supplement rows (after name/tvg-id/URL dedup).
 */
object GlobalFreeTvConfig {
    const val PROVIDER_TAG = "GlobalFreeTV"
    const val ID_PREFIX = "gft:"
    const val REFERER = "https://www.globalfreetv.com/"
    const val ORIGIN = "https://www.globalfreetv.com"
    const val SITE_CHANNELS_URL = "https://www.globalfreetv.com/channels"
    const val API_BASE_URL = "https://api.globalfreetv.com"

    /** Cap unique rows after DaddyLive / URL / tvg-id dedup (Fire Stick sync budget). */
    const val MAX_CHANNELS_AFTER_DEDUP = 250

    /** How many top-liked catalog rows to consider before stream resolve. */
    const val CANDIDATE_CHANNELS = 400

    const val PAGE_SIZE = 100
    const val STREAM_FETCH_CONCURRENCY = 6
    const val FETCH_BUDGET_MS = 45_000L
    const val CONNECT_TIMEOUT_MS = 8_000L
    const val READ_TIMEOUT_MS = 12_000L
    const val CALL_TIMEOUT_MS = 15_000L
    const val MAX_BYTES_PER_RESPONSE = 2 * 1024 * 1024

    fun channelsUrl(page: Int, pageSize: Int = PAGE_SIZE): String =
        "$API_BASE_URL/channels?page=$page&pageSize=$pageSize&orderBy=likes&order=DESC"

    fun streamsUrl(channelId: String): String =
        "$API_BASE_URL/channels/${java.net.URLEncoder.encode(channelId, Charsets.UTF_8.name())}/streams"

    fun countryTag(country: String?): String {
        val code = country?.trim()?.lowercase().orEmpty()
        return when {
            code.isEmpty() || code == "xx" || code == "int" || code == "ww" -> "#international"
            else -> "#$code"
        }
    }

    fun isPlayableHttpStream(url: String): Boolean {
        val u = url.trim().lowercase()
        if (!u.startsWith("http://") && !u.startsWith("https://")) return false
        if ("youtube.com" in u || "youtu.be" in u || "twitch.tv" in u) return false
        return true
    }
}
