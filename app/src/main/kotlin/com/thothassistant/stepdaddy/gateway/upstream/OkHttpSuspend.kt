package com.thothassistant.stepdaddy.gateway.upstream

import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import okhttp3.Call
import okhttp3.Callback
import okhttp3.HttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import java.io.IOException
import java.nio.charset.Charset
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

suspend fun OkHttpClient.executeAsync(request: Request): Response = newCall(request).awaitResponse()

@OptIn(ExperimentalCoroutinesApi::class)
private suspend fun Call.awaitResponse(): Response =
    suspendCancellableCoroutine { cont ->
        cont.invokeOnCancellation { cancel() }
        enqueue(
            object : Callback {
                override fun onFailure(call: Call, e: IOException) {
                    if (cont.isActive) cont.resumeWithException(e)
                }

                override fun onResponse(call: Call, response: Response) {
                    // A cancellation can win after the callback but before the coroutine resumes.
                    cont.resume(response) { response.close() }
                }
            },
        )
    }

/** Close the response and cancel a blocked body read when the downstream request goes away. */
internal suspend fun <T> Call.useAsyncResponse(block: suspend (Response) -> T): T =
    coroutineScope {
        val upstream = this@useAsyncResponse
        val finished = AtomicBoolean(false)
        val cancelBody = launch(start = CoroutineStart.UNDISPATCHED) {
            try {
                awaitCancellation()
            } finally {
                if (!finished.get()) upstream.cancel()
            }
        }
        try {
            upstream.awaitResponse().use { block(it) }
        } catch (exc: IOException) {
            // Closing a socket to interrupt a cancelled body read surfaces as IOException.
            // Keep downstream cancellation distinct from a real upstream failure or timeout.
            currentCoroutineContext().ensureActive()
            throw exc
        } finally {
            finished.set(true)
            cancelBody.cancel()
        }
    }

class HttpStatusException(
    val code: Int,
    val url: HttpUrl,
    val responseMessage: String? = null,
    val retryAfter: String? = null,
) : IOException("HTTP $code for $url")

class BodyTooLargeException(
    val url: HttpUrl,
    val maxBytes: Long,
) : IOException("body exceeds ${maxBytes}B for $url")

suspend fun OkHttpClient.getText(
    request: Request,
    maxBytes: Long = GatewayConfig.DEFAULT_GET_TEXT_MAX_BYTES,
): String = withContext(Dispatchers.IO) {
    newCall(request).useAsyncResponse { response ->
        if (!response.isSuccessful) {
            throw HttpStatusException(
                code = response.code,
                url = response.request.url,
                responseMessage = response.message,
                retryAfter = response.header("Retry-After"),
            )
        }
        val body = response.body ?: return@useAsyncResponse ""
        val charset: Charset = body.contentType()?.charset(Charsets.UTF_8) ?: Charsets.UTF_8
        body.readLimitedBuffer(response.request.url, maxBytes).readString(charset)
    }
}
