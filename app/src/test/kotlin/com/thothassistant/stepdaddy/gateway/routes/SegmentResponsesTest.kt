package com.thothassistant.stepdaddy.gateway.routes

import com.thothassistant.stepdaddy.gateway.upstream.SegmentFormat
import com.thothassistant.stepdaddy.gateway.upstream.segmentFormat
import com.thothassistant.stepdaddy.gateway.upstream.useAsyncResponse
import io.ktor.http.ContentType
import io.ktor.server.application.call
import io.ktor.server.cio.CIO
import io.ktor.server.engine.embeddedServer
import io.ktor.server.routing.get
import io.ktor.server.routing.routing
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okio.Buffer
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Test

class SegmentResponsesTest {
    @Test
    fun cioStreamsFixedAndChunkedMediaWithoutClosingUpstreamEarly() = runBlocking {
        MockWebServer().use { upstream ->
            val media = ByteArray(188 * 4096) { if (it % 188 == 0) 0x47 else 0x15 }
            upstream.enqueue(MockResponse().setBody(Buffer().write(media)))
            upstream.enqueue(MockResponse().setChunkedBody(Buffer().write(media), 8192))
            val upstreamHttp = OkHttpClient()
            val playerHttp = OkHttpClient()
            val engine = embeddedServer(CIO, host = "127.0.0.1", port = 0) {
                routing {
                    get("/segment") {
                        val request = Request.Builder().url(upstream.url("/fixture.ts")).build()
                        upstreamHttp.newCall(request).useAsyncResponse { response ->
                            val body = checkNotNull(response.body)
                            check(withContext(Dispatchers.IO) { segmentFormat(body.source()) } == SegmentFormat.MPEG_TS)
                            call.streamPlainSegment(body, ContentType("video", "mp2t"))
                        }
                    }
                }
            }.start(wait = false)
            try {
                val port = engine.resolvedConnectors().single().port
                repeat(2) {
                    val request = Request.Builder().url("http://127.0.0.1:$port/segment").build()
                    withContext(Dispatchers.IO) {
                        playerHttp.newCall(request).execute().use { response ->
                            assertEquals(200, response.code)
                            assertEquals("video/mp2t", response.header("Content-Type"))
                            assertArrayEquals(media, response.body!!.bytes())
                        }
                    }
                }
            } finally {
                engine.stop(100, 2_000)
                for (client in listOf(upstreamHttp, playerHttp)) {
                    client.connectionPool.evictAll()
                    client.dispatcher.executorService.shutdown()
                }
            }
        }
    }
}
