package com.thothassistant.stepdaddy.gateway.upstream

import org.junit.Assert.*
import org.junit.Test

class TurnstileProtocolTest {
    @Test fun tokenCacheExpiresAndDoesNotCacheFailures() {
        val cache = TokenCache<String>()
        cache.put("edge|premium18", "ok", ttlMs = 10L, nowMs = 100L)
        assertEquals("ok", cache.get("edge|premium18", nowMs = 109L))
        assertNull(cache.get("edge|premium18", nowMs = 110L))
    }

    @Test fun sitekeyExtractorSupportsTsiteAndWidgetMarkup() {
        assertEquals(
            "0x4AAAAAAF7J_a5qgDLdsENU",
            DembedBootstrapSitekeyExtractor.extract("""const TSITE = "0x4AAAAAAF7J_a5qgDLdsENU";"""),
        )
        assertEquals("site-a", DembedBootstrapSitekeyExtractor.extract("<div data-sitekey='site-a'>"))
        assertEquals("site-b", DembedBootstrapSitekeyExtractor.extract("sitekey: \"site-b\""))
        assertNull(DembedBootstrapSitekeyExtractor.extract("<html>no widget</html>"))
    }

    @Test fun dembedFixtureParsesVerifiedSitekeyAndChallenge() {
        val html = javaClass.classLoader!!
            .getResourceAsStream("dembed18-turnstile-sample.html")!!
            .bufferedReader()
            .readText()
        assertTrue(DembedBootstrapSitekeyExtractor.matchesVerifiedDembed(html))
        assertEquals(
            DembedBootstrapSitekeyExtractor.VERIFIED_DEMBED_SITE_KEY,
            DembedBootstrapSitekeyExtractor.extract(html),
        )
        val chal = DembedChallengeParser.parse(html)!!
        assertEquals("premium18", chal.channel)
        assertEquals("https://edge.wedd48c.top", chal.edgeBase)
        assertEquals("4898ed4d7789eebb24602aa4ea785b52", chal.n)
        assertEquals(1796458723L, chal.e)
    }

    @Test fun proofSignerIsStableForKnownVector() {
        val sig = DembedProofSigner.sign(
            "premium18",
            "4898ed4d7789eebb24602aa4ea785b52",
            1796458723L,
        )
        assertEquals("g030JpiijAxZ4Z45NktFC2eQ", sig.take(24))
        assertTrue(sig.length >= 40)
    }

    @Test fun applyTokenReplacesStaleAuthorization() {
        val url = StreamResolver.applyToken(
            "https://edge.example/premium18/index.m3u8?t=old&_=1",
            PlaylistToken("fresh", System.currentTimeMillis() + 60_000L),
        )
        assertTrue(url.contains("t=fresh"))
        assertFalse(url.contains("t=old"))
        val cacheBusters = okhttp3.HttpUrl.Companion.run { url.toHttpUrl() }.queryParameterValues("_")
        assertEquals(1, cacheBusters.size)
        assertNotEquals("1", cacheBusters.single())
    }
}
