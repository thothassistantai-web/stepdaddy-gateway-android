package com.thothassistant.stepdaddy.gateway.upstream

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class NtvCxCatalogMirrorTest {
    @Test
    fun `catalog candidates include ntv st failover`() {
        val urls = NtvCxCdnLiveConfig.CHANNELS_API_CANDIDATES
        assertEquals(NtvCxCdnLiveConfig.CHANNELS_API, urls.first())
        assertTrue(urls.any { it.contains("ntv.st") })
    }

    @Test
    fun `parseCatalogJson ignores dlhd and keeps cdnlive hesgoales`() {
        val json = """
            {"success":true,"channels":[
              {"server":"dlhd","channel_name":"ABC USA","channel_code":"","channel_url":"","channel_image":""},
              {"server":"cdnlive","channel_name":"Canal 9 HD DK","channel_code":"dk","channel_url":"https://cdnlivetv.tv/x","channel_image":""},
              {"server":"hesgoales","channel_name":"beIN","channel_code":"","channel_url":"https://hesgoal.team/ntvtvplayer.html?id=BEIN","channel_image":""}
            ]}
        """.trimIndent()
        val rows = NtvCxCdnLiveResolver.parseCatalogJson(json)
        assertEquals(2, rows.size)
        assertTrue(rows.any { it.server == "cdnlive" && it.name == "Canal 9 HD DK" })
        assertTrue(rows.any { it.server == "hesgoales" && it.streamPageUrl!!.contains("hesgoal") })
    }
}
