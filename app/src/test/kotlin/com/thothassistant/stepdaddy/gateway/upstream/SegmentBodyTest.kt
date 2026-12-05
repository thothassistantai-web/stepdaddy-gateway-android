package com.thothassistant.stepdaddy.gateway.upstream

import com.thothassistant.stepdaddy.gateway.diagnostics.DynamicSlotLimiter
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.ResponseBody
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.SocketPolicy
import okio.Buffer
import okio.BufferedSource
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.util.concurrent.TimeUnit

class SegmentBodyTest {
    @Test
    fun identifiesPlainTransportStreamWithoutConsumingIt() {
        val data = ByteArray(188 * 3) { i -> if (i % 188 == 0) 0x47 else 0 }
        val source = Buffer().write(data)
        assertEquals(SegmentFormat.MPEG_TS, segmentFormat(source))
        assertArrayEquals(data, source.readByteArray())
    }

    @Test
    fun detectsFragmentedMp4AndKeepsWrappedMediaOnBoundedPath() {
        assertEquals(SegmentFormat.PASSTHROUGH, segmentFormat(Buffer().writeUtf8("\u0000\u0000\u0000\u0018moofdata")))
        val pngHeader = byteArrayOf(0x89.toByte(), 0x50, 0x4e, 0x47, 13, 10, 26, 10)
        assertEquals(SegmentFormat.NEEDS_INSPECTION, segmentFormat(Buffer().write(pngHeader)))
    }

    @Test
    fun enforcesLimitWhenLengthIsKnownOrChunked() {
        val url = "http://localhost/fixture.ts".toHttpUrl()
        fun body(data: ByteArray, length: Long): ResponseBody = object : ResponseBody() {
            private val dataSource = Buffer().write(data)
            override fun contentType(): okhttp3.MediaType? = null
            override fun contentLength() = length
            override fun source(): BufferedSource = dataSource
        }
        val data = ByteArray(16) { it.toByte() }
        assertArrayEquals(data, body(data, -1).use { it.readLimited(url, 16) })
        assertThrows(BodyTooLargeException::class.java) {
            body(data, 16).use { it.readLimited(url, 15) }
        }
        assertThrows(BodyTooLargeException::class.java) {
            body(data, -1).use { it.readLimited(url, 15) }
        }
    }

    @Test
    fun stalledBodyTimesOutAndReleasesSlotForNextRequest() = runBlocking {
        MockWebServer().use { upstream ->
            upstream.enqueue(MockResponse().setBody("late").setBodyDelay(2, TimeUnit.SECONDS))
            upstream.enqueue(MockResponse().setBody("next"))
            val http = OkHttpClient.Builder().callTimeout(300, TimeUnit.MILLISECONDS).build()
            val slot = DynamicSlotLimiter()
            val request = Request.Builder().url(upstream.url("/segment")).build()
            suspend fun fetch(): String? = slot.withSlot(limit = { 1 }, waitMs = 0) {
                http.newCall(request).useAsyncResponse { response ->
                    withContext(Dispatchers.IO) { response.body!!.string() }
                }
            }
            val failure = runCatching { fetch() }.exceptionOrNull()
            assertTrue("expected an I/O timeout, got $failure", failure is IOException)
            assertEquals(0, slot.inFlight)
            assertEquals("next", fetch())
            http.connectionPool.evictAll()
            http.dispatcher.executorService.shutdown()
        }
    }

    @Test
    fun downstreamCancellationReleasesSlotDuringBodyRead() = runBlocking {
        MockWebServer().use { upstream ->
            upstream.enqueue(MockResponse().setBody("late").setBodyDelay(2, TimeUnit.SECONDS))
            val http = OkHttpClient()
            val slot = DynamicSlotLimiter()
            val headers = CompletableDeferred<Unit>()
            val request = Request.Builder().url(upstream.url("/segment")).build()
            try {
                val player = launch {
                    slot.withSlot(limit = { 1 }, waitMs = 0) {
                        http.newCall(request).useAsyncResponse { response ->
                            headers.complete(Unit)
                            withContext(Dispatchers.IO) { response.body!!.string() }
                        }
                    }
                }
                withTimeout(2_000) { headers.await() }
                assertEquals(1, slot.inFlight)
                withTimeout(1_000) { player.cancelAndJoin() }
                assertEquals(0, slot.inFlight)
            } finally {
                http.connectionPool.evictAll()
                http.dispatcher.executorService.shutdown()
            }
        }
    }

    @Test
    fun truncatedSegmentIsNotReportedAsComplete() = runBlocking {
        MockWebServer().use { upstream ->
            upstream.enqueue(MockResponse().setBody("x".repeat(128 * 1024))
                .setSocketPolicy(SocketPolicy.DISCONNECT_DURING_RESPONSE_BODY))
            val http = OkHttpClient()
            val request = Request.Builder().url(upstream.url("/segment")).build()
            val failure = runCatching {
                http.newCall(request).useAsyncResponse { response ->
                    withContext(Dispatchers.IO) { response.body!!.readLimited(request.url, 1024 * 1024) }
                }
            }.exceptionOrNull()
            assertTrue("expected a truncated HTTP-body error, got $failure", failure is IOException)
            http.connectionPool.evictAll()
            http.dispatcher.executorService.shutdown()
        }
    }
}
