package com.thothassistant.stepdaddy.gateway.upstream

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class DaddyLiveEventResolverTest {
    private val resolver = DaddyLiveEventResolver()

    @Test
    fun parseFeeds_readsTvAndTv2Schedules() {
        val tv = javaClass.getResourceAsStream("/dlhd-tv-sample.json")!!.bufferedReader().readText()
        val tv2 = javaClass.getResourceAsStream("/dlhd-tv2-sample.json")!!.bufferedReader().readText()
        val (events, stats) = resolver.parseFeeds(tv, tv2)
        assertEquals(2, stats.tvEvents)
        assertEquals(1, stats.tv2Events)
        assertTrue(events.any { it.title.contains("NASCAR", ignoreCase = true) })
        assertTrue(events.any { it.title.contains("Mariners", ignoreCase = true) })
        assertTrue(events.any { it.streams.any { s -> s.source == DaddyLiveEventResolver.StreamSource.TV2 } })
    }

    @Test
    fun parseHomepageHtml_readsWatchPhpChannels() {
        val html = """
            <div class="schedule__dayTitle">Tuesday 17th Nov 2026 - Schedule Time UK GMT</div>
            <div class="schedule__catHeader" tabindex="0">
              <div class="card__meta">Tennis 🎾</div>
            </div>
            <div class="schedule__event">
              <div class="schedule__eventHeader">
                <span class="schedule__time" data-time="13:00">13:00</span>
                <span class="schedule__eventTitle">Davis Cup Finals</span>
              </div>
              <div class="schedule__channels">
                <a target="_blank" href="/watch.php?id=61" title="beIN SPORTS 1 English">beIN SPORTS 1 English</a>
                <a target="_blank" href="/watch.php?id=40" title="Tennis Channel">Tennis Channel</a>
              </div>
            </div>
        """.trimIndent()
        val events = resolver.parseHomepageHtml(html)
        assertEquals(1, events.size)
        assertEquals("Davis Cup Finals", events[0].title)
        assertEquals("13:00", events[0].timeLabel)
        assertEquals("Tennis 🎾", events[0].category)
        assertTrue(events[0].dateKey.contains("Tuesday"))
        assertEquals(2, events[0].streams.size)
        assertEquals("61", events[0].streams[0].channelId)
        assertEquals("beIN SPORTS 1 English", events[0].streams[0].label)
        assertEquals(DaddyLiveEventResolver.StreamSource.TV, events[0].streams[0].source)
    }
}
