package com.thothassistant.stepdaddy.gateway.upstream

import okhttp3.HttpUrl
import okhttp3.ResponseBody
import okio.Buffer
import okio.BufferedSource

/** Media we can forward unchanged without keeping an entire segment in the gateway heap. */
internal enum class SegmentFormat {
    MPEG_TS,
    PASSTHROUGH,
    NEEDS_INSPECTION,
}

internal fun segmentFormat(source: BufferedSource): SegmentFormat {
    // 189 bytes suffice to check two MPEG-TS packet sync markers. request() doesn't consume data.
    val twoPackets = source.request(189)
    val data = source.buffer
    if (data.size == 0L) return SegmentFormat.PASSTHROUGH
    if (data[0] == 0x47.toByte() && (!twoPackets || data[188] == 0x47.toByte())) {
        return SegmentFormat.MPEG_TS
    }
    if (data.size >= 8L) {
        val box = source.peek().apply { skip(4) }.readUtf8(4)
        if (box in setOf("ftyp", "styp", "moof", "sidx", "moov", "mdat")) {
            return SegmentFormat.PASSTHROUGH
        }
    }
    return SegmentFormat.NEEDS_INSPECTION
}

internal fun ResponseBody.readLimited(url: HttpUrl, maxBytes: Long): ByteArray =
    readLimitedBuffer(url, maxBytes).readByteArray()

internal fun ResponseBody.readLimitedBuffer(url: HttpUrl, maxBytes: Long): Buffer {
    require(maxBytes > 0 && maxBytes < Int.MAX_VALUE)
    if (contentLength() > maxBytes) throw BodyTooLargeException(url, maxBytes)
    val source = source()
    val buffer = Buffer()
    while (buffer.size <= maxBytes) {
        val read = source.read(buffer, minOf(8192L, maxBytes + 1L - buffer.size))
        if (read == -1L) return buffer
    }
    throw BodyTooLargeException(url, maxBytes)
}
