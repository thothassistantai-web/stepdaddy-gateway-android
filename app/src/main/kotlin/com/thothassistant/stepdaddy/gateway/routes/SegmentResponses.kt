package com.thothassistant.stepdaddy.gateway.routes

import io.ktor.http.ContentType
import io.ktor.server.application.ApplicationCall
import io.ktor.server.response.respondOutputStream
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.ResponseBody

/** Caller owns [body] until this response has been written or cancelled. */
internal suspend fun ApplicationCall.streamPlainSegment(body: ResponseBody, contentType: ContentType) {
    val length = body.contentLength().takeIf { it >= 0L }
    respondOutputStream(contentType = contentType, contentLength = length) {
        val output = this
        withContext(Dispatchers.IO) { body.byteStream().copyTo(output, 32 * 1024) }
    }
}
