package com.thothassistant.stepdaddy.gateway.upstream

import okhttp3.FormBody
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.json.JSONObject
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/** Cloudflare Turnstile widget response (not the dembed page ticket). */
data class TurnstileTicket(
    val value: String,
    val obtainedAtMs: Long = System.currentTimeMillis(),
    val expiresAtMs: Long = obtainedAtMs + DEFAULT_TURNSTILE_TTL_MS,
    val cookies: Map<String, String> = emptyMap(),
    /** UA used by the WebView that solved the widget — redeem must match. */
    val userAgent: String? = null,
) {
    fun isUsable(nowMs: Long = System.currentTimeMillis()): Boolean =
        value.isNotBlank() && nowMs + 5_000L < expiresAtMs

    companion object {
        const val DEFAULT_TURNSTILE_TTL_MS: Long = 300_000L
    }
}

/** dembed redeem response used as playlist-token `ticket` query param. */
data class PageTicket(
    val value: String,
    val obtainedAtMs: Long = System.currentTimeMillis(),
    val expiresAtMs: Long = obtainedAtMs + DEFAULT_PAGE_TICKET_TTL_MS,
    val cookies: Map<String, String> = emptyMap(),
    val userAgent: String? = null,
) {
    fun isUsable(nowMs: Long = System.currentTimeMillis()): Boolean =
        value.isNotBlank() && nowMs + 5_000L < expiresAtMs

    companion object {
        const val DEFAULT_PAGE_TICKET_TTL_MS: Long = 120_000L
    }
}

/** Produces a Turnstile widget token from a real browser/WebView challenge flow. */
interface TurnstileTicketProvider {
    suspend fun obtain(siteKey: String, pageUrl: String): TurnstileTicket

    /**
     * Providers that own a browser context can solve AND redeem inside it (same cookie jar
     * and UA as the widget). Returns null when unsupported — caller then redeems over HTTP.
     */
    suspend fun obtainPageTicket(challenge: DembedChallenge, pageUrl: String): PageTicket? = null
}

/** Explicit default: Android's HTTP stack cannot solve a browser challenge by itself. */
object UnavailableTurnstileTicketProvider : TurnstileTicketProvider {
    override suspend fun obtain(siteKey: String, pageUrl: String): TurnstileTicket =
        throw TurnstileHandshakeException("turnstile_ticket_provider_unconfigured")
}

data class PlaylistToken(
    val value: String,
    val expiresAtMs: Long,
    val cookies: Map<String, String> = emptyMap(),
) {
    fun isUsable(nowMs: Long = System.currentTimeMillis()): Boolean =
        value.isNotBlank() && nowMs + 5_000L < expiresAtMs
}

/** Small, thread-safe TTL cache. Failed exchanges are never inserted. */
class TokenCache<V> {
    private data class Entry<V>(val value: V, val expiresAtMs: Long)
    private val values = ConcurrentHashMap<String, Entry<V>>()

    fun get(key: String, nowMs: Long = System.currentTimeMillis()): V? {
        val entry = values[key] ?: return null
        if (nowMs >= entry.expiresAtMs) {
            values.remove(key, entry)
            return null
        }
        return entry.value
    }

    fun put(key: String, value: V, ttlMs: Long, nowMs: Long = System.currentTimeMillis()) {
        if (ttlMs > 0L) values[key] = Entry(value, nowMs + ttlMs)
    }

    fun invalidate(key: String) { values.remove(key) }
    fun clear() { values.clear() }
}

data class DembedChallenge(
    val siteKey: String,
    val channel: String,
    val edgeBase: String,
    val src: String?,
    val n: String,
    val e: Long,
    val m: String,
)

object DembedChallengeParser {
    private val tsiteRe = Regex("""const\s+TSITE\s*=\s*["']([^"']+)["']""")
    private val channelRe = Regex("""const\s+CHANNEL\s*=\s*["']([^"']+)["']""")
    private val edgeRe = Regex("""const\s+EDGE\s*=\s*["']([^"']+)["']""")
    private val srcRe = Regex("""const\s+SRC\s*=\s*["']([^"']+)["']""")
    private val chalRe = Regex("""const\s+CHAL\s*=\s*(\{[^}]+\})""")

    fun parse(html: String): DembedChallenge? {
        val siteKey = tsiteRe.find(html)?.groupValues?.get(1)
            ?: DembedBootstrapSitekeyExtractor.extract(html)
            ?: return null
        val channel = channelRe.find(html)?.groupValues?.get(1) ?: return null
        val edgeBase = edgeRe.find(html)?.groupValues?.get(1)?.trimEnd('/') ?: return null
        val src = srcRe.find(html)?.groupValues?.get(1)
        val chalJson = chalRe.find(html)?.groupValues?.get(1) ?: return null
        val chal = JSONObject(chalJson)
        val n = chal.optString("n")
        val m = chal.optString("m")
        val e = chal.optLong("e", 0L)
        if (n.isBlank() || m.isBlank() || e <= 0L) return null
        return DembedChallenge(siteKey, channel, edgeBase, src, n, e, m)
    }
}

/**
 * HMAC key embedded in dembed daddy.min.js `proofKeyBytes()` (player build 1795242731).
 * Rotate if the player asset changes.
 */
object DembedProofSigner {
    private val KEY = hexToBytes("b7fec5f0095bed75e5ef5f5222a732a41343b1ebb65f6490d926eaf7538b3137")

    fun sign(channel: String, n: String, e: Long): String {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(KEY, "HmacSHA256"))
        val raw = mac.doFinal("$channel|$n|$e".toByteArray(Charsets.UTF_8))
        return b64Url(raw)
    }

    private fun b64Url(bytes: ByteArray): String =
        java.util.Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)

    private fun hexToBytes(hex: String): ByteArray {
        require(hex.length % 2 == 0)
        return ByteArray(hex.length / 2) { i ->
            hex.substring(i * 2, i * 2 + 2).toInt(16).toByte()
        }
    }
}

interface PageTicketClient {
    suspend fun redeem(pageUrl: String, challenge: DembedChallenge, turnstile: TurnstileTicket): PageTicket
}

class HttpPageTicketClient(
    private val client: OkHttpClient,
) : PageTicketClient {
    override suspend fun redeem(
        pageUrl: String,
        challenge: DembedChallenge,
        turnstile: TurnstileTicket,
    ): PageTicket {
        val proof = DembedProofSigner.sign(challenge.channel, challenge.n, challenge.e)
        val body = FormBody.Builder()
            .add("redeem", "1")
            .add("n", challenge.n)
            .add("e", challenge.e.toString())
            .add("m", challenge.m)
            .add("p", proof)
            .add("cf-turnstile-response", turnstile.value)
            .build()
        val origin = CdnPlaylistAccess.origin(pageUrl) ?: "https://dembed.st"
        val ua = turnstile.userAgent?.takeIf { it.isNotBlank() } ?: GatewayConfig.USER_AGENT
        val request = Request.Builder().url(pageUrl).post(body)
            .header("User-Agent", ua)
            .header("Origin", origin)
            .header("Referer", pageUrl)
            .header("Accept", "application/json, text/plain, */*")
            .apply {
                if (turnstile.cookies.isNotEmpty()) {
                    header("Cookie", turnstile.cookies.entries.joinToString("; ") { "${it.key}=${it.value}" })
                }
            }
            .build()
        val response = try {
            client.getText(request)
        } catch (exc: HttpStatusException) {
            throw TurnstileHandshakeException("page_ticket_http_${exc.code}")
        }
        val json = JSONObject(response)
        val ticket = when {
            json.optString("ticket").isNotBlank() -> json.getString("ticket")
            response.isNotBlank() && !response.trimStart().startsWith("{") -> response.trim()
            else -> json.optString("token")
        }
        if (ticket.isBlank()) throw TurnstileHandshakeException("page_ticket_missing")
        return PageTicket(ticket, cookies = turnstile.cookies, userAgent = ua)
    }
}

interface PlaylistTokenClient {
    suspend fun exchange(edgeBase: String, slug: String, ticket: PageTicket, referer: String): PlaylistToken
}

/**
 * Edge playlist-token exchange. Sends dembed page ticket as `tk` query param only —
 * never as `cf-turnstile-response` (that belongs on the redeem POST).
 */
class HttpPlaylistTokenClient(
    private val client: OkHttpClient,
    private val tokenTtlCapMs: Long = 120_000L,
) : PlaylistTokenClient {
    override suspend fun exchange(
        edgeBase: String,
        slug: String,
        ticket: PageTicket,
        referer: String,
    ): PlaylistToken {
        val base = edgeBase.trimEnd('/').toHttpUrl()
        val url = base.newBuilder().addPathSegments("api/playlist-token")
            .addQueryParameter("slug", slug)
            // daddy.min.js: `${EDGE}/api/playlist-token?slug=<CHANNEL>&tk=<page ticket>`
            .addQueryParameter("tk", ticket.value)
            .build()
        val origin = CdnPlaylistAccess.origin(referer)
        val ua = ticket.userAgent?.takeIf { it.isNotBlank() } ?: GatewayConfig.USER_AGENT
        val request = Request.Builder().url(url).get()
            .header("User-Agent", ua)
            .header("Accept", "application/json")
            .header("Referer", referer)
            .apply {
                if (origin != null) header("Origin", origin)
                if (ticket.cookies.isNotEmpty()) {
                    header("Cookie", ticket.cookies.entries.joinToString("; ") { "${it.key}=${it.value}" })
                }
            }
            .build()
        val response = try {
            client.getText(request)
        } catch (exc: HttpStatusException) {
            throw TurnstileHandshakeException("playlist_token_http_${exc.code}")
        }
        val json = JSONObject(response)
        val value = json.optString("token").ifBlank { json.optString("playlist_token") }
        if (value.isBlank()) throw TurnstileHandshakeException("playlist_token_missing")
        val ttlMs = (json.optLong("ttl", tokenTtlCapMs / 1_000L) * 1_000L)
            .coerceIn(10_000L, tokenTtlCapMs)
        return PlaylistToken(value, System.currentTimeMillis() + ttlMs)
    }
}

class TurnstileHandshakeException(message: String) : IOException(message)

/** Token-bearing URL mutation is kept separate so HLS refresh and cold resolve share semantics. */
object StreamResolver {
    fun applyToken(m3u8Url: String, token: PlaylistToken): String =
        m3u8Url.toHttpUrl().newBuilder()
            .removeAllQueryParameters("t")
            .removeAllQueryParameters("ticket")
            .removeAllQueryParameters("tk")
            .removeAllQueryParameters("_")
            .addQueryParameter("t", token.value)
            .addQueryParameter("_", System.currentTimeMillis().toString())
            .build().toString()
}

object DembedBootstrapSitekeyExtractor {
    const val VERIFIED_DEMBED_SITE_KEY = "0x4AAAAAAF7J_a5qgDLdsENU"
    private val patterns = listOf(
        Regex("""const\s+TSITE\s*=\s*["']([^"']+)["']"""),
        Regex("""data-sitekey\s*=\s*["']([^"']+)""", RegexOption.IGNORE_CASE),
        Regex("""sitekey\s*[:=]\s*["']([^"']+)""", RegexOption.IGNORE_CASE),
    )

    fun extract(html: String): String? = patterns.firstNotNullOfOrNull { it.find(html)?.groupValues?.get(1) }

    fun isVerifiedDembedPlayer(html: String): Boolean =
        extract(html) == VERIFIED_DEMBED_SITE_KEY &&
            Regex("const\\s+CHANNEL\\s*=", RegexOption.IGNORE_CASE).containsMatchIn(html) &&
            Regex("const\\s+EDGE\\s*=", RegexOption.IGNORE_CASE).containsMatchIn(html) &&
            Regex("const\\s+CHAL\\s*=", RegexOption.IGNORE_CASE).containsMatchIn(html)

    fun matchesVerifiedDembed(html: String): Boolean = isVerifiedDembedPlayer(html)
}
