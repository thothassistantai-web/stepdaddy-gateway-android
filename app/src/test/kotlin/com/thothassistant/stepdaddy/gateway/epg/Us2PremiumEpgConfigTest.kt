package com.thothassistant.stepdaddy.gateway.epg

import org.junit.Assert.assertTrue
import org.junit.Test

class Us2PremiumEpgConfigTest {
    @Test
    fun premiumIdsIncludeMgmPlusAndLmnUs2() {
        assertTrue(Us2PremiumEpgConfig.PREMIUM_PLAYLIST_IDS.contains("MGM+.HD.us2"))
        assertTrue(Us2PremiumEpgConfig.PREMIUM_PLAYLIST_IDS.contains("LMN.HD.us2"))
        assertTrue(Us2PremiumEpgConfig.PREMIUM_PLAYLIST_IDS.contains("Home.and.Garden.Television.HD.us2"))
        assertTrue(Us2PremiumEpgConfig.PREMIUM_PLAYLIST_IDS.contains("Paramount+.with.Showtime.HD.us2"))
        assertTrue(Us2PremiumEpgConfig.BUNDLED_ASSET.endsWith("extract.xml.gz"))
    }
}
