package com.thothassistant.stepdaddy.gateway.upstream

object NtvCxCdnLiveConfig {
    const val BASE_URL = "https://www.ntv.cx"

    /** Primary catalog host (same JSON schema as ntv.st). */
    const val CHANNELS_API = "$BASE_URL/api/get-channels"

    /**
     * Catalog JSON mirrors — ntv.st serves an identical `/api/get-channels` payload
     * (cdnlive + hesgoales + dlhd). dlhd rows are ignored by [NtvCxCdnLiveResolver.parseCatalogJson];
     * ntv.st is used only as failover when ntv.cx is unreachable.
     */
    val CHANNELS_API_CANDIDATES: List<String> = listOf(
        CHANNELS_API,
        "https://ntv.st/api/get-channels",
        "https://www.ntv.st/api/get-channels",
    )

    /** Upstream hard-caps page size (~100); paginate with offset until has_more=false. */
    const val CATALOG_PAGE_LIMIT = 100

    const val GROUP_TITLE = "📡 | Extra | 24/7"

    /** Max 24/7 rows merged from ntv.cx (cdnlive + hesgoales, ~950 total). */
    const val MAX_CHANNELS = 1000

    const val FETCH_TIMEOUT_MS = 65_000L

    /** ntv.cx cold-cache API can exceed 65s on slow links; site allows ~65s + retries. */
    const val CATALOG_FETCH_TIMEOUT_MS = 120_000L

    const val CATALOG_FETCH_RETRIES = 3

    const val MAX_CHANNELS_JSON_BYTES = 12 * 1024 * 1024

    const val REFERER = "https://cdnlivetv.tv/"

    const val ORIGIN = "https://cdnlivetv.tv"

    const val PLAYER_REFERER = "https://www.ntv.cx/"

    /** Falcon embed host (2026: hesgoal.team → wideiptv.top player). */
    const val HESGOALES_REFERER = "https://hesgoal.team/"

    const val HESGOALES_ORIGIN = "https://hesgoal.team"

    const val WIDEIPTV_ORIGIN = "https://wideiptv.top"

    const val WIDEIPTV_PLAYER_BASE = "$WIDEIPTV_ORIGIN/player/"

    const val CATALOG_USER_AGENT =
        "Mozilla/5.0 (Linux; Android 11; Android TV) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0.0.0 Safari/537.36"

    const val PLAYER_PLAN = "free"
}
