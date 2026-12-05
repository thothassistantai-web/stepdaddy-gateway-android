package com.thothassistant.stepdaddy.gateway.epg

/**
 * Compact epgshare US2 extracts for premium cable ids that iptv-org maps as stubs.
 * Host refresh: `python3 scripts/fetch-us2-premium-epg.py`.
 */
object Us2PremiumEpgConfig {
    const val BUNDLED_ASSET = "epg_us2_premium/extract.xml.gz"
    const val RUNTIME_RELATIVE = "epg/us2_premium/extract.xml.gz"

    /** Playlist tvg-ids that prefer real US2 titles over iptv-org "Live programming". */
    val PREMIUM_PLAYLIST_IDS: Set<String> = setOf(
        "MGM+.HD.us2",
        "LMN.HD.us2",
        "MGM+.Hits.HD.us2",
        "MGM+.Marquee.HD.us2",
        "MGM+.Drive-In.us2",
        // High-value cable nets remapped from empty/stub iptv-org *.us ids.
        "ReelzChannel.HD.us2",
        "Hallmark.Mystery.HD.us2",
        "Home.and.Garden.Television.HD.us2",
        "Turner.Classic.Movies.HD.us2",
        "Paramount+.with.Showtime.HD.us2",
        "Starz.Kids.HD.us2",
        "ION.Television.HD.us2",
        "Family.Entertainment.Television.us2",
        "Crime.and.Investigation.Network.HD.us2",
        "Smithsonian.HD.Network.us2",
        "Heroes.and.Icons.Network.SD.us2",
        "WE.tv.HD.us2",
    )

    const val US2_FEED_URL = "https://epgshare01.online/epgshare01/epg_ripper_US2.xml.gz"
}
