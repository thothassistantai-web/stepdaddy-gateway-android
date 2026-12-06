package com.thothassistant.stepdaddy.gateway.network

import okhttp3.OkHttpClient
import java.net.HttpURLConnection
import java.net.InetSocketAddress
import java.net.Socket
import java.net.Proxy
import java.net.URL
import java.util.concurrent.TimeUnit

/**
 * Loopback /health clients must never inherit a system HTTP proxy.
 * A dead LAN proxy (HTTP 501) previously made the UI show Offline while the
 * gateway was healthy on 127.0.0.1.
 */
object LoopbackHttp {
    fun okHttp(
        connectTimeoutSec: Long = 5L,
        readTimeoutSec: Long = 12L,
    ): OkHttpClient =
        OkHttpClient.Builder()
            .proxy(Proxy.NO_PROXY)
            .connectTimeout(connectTimeoutSec, TimeUnit.SECONDS)
            .readTimeout(readTimeoutSec, TimeUnit.SECONDS)
            .build()

    /**
     * Raw TCP connect to the loopback gateway port. The kernel completes the handshake even
     * while the CIO loop is GC-paused, so this separates "engine dead" (refused) from "slow".
     * Never call on the main thread.
     */
    fun isPortListening(port: Int, timeoutMs: Int = 1_500): Boolean =
        runCatching {
            Socket(Proxy.NO_PROXY).use { socket ->
                socket.connect(InetSocketAddress("127.0.0.1", port), timeoutMs)
                true
            }
        }.getOrDefault(false)

    fun openConnection(url: String): HttpURLConnection =
        (URL(url).openConnection(Proxy.NO_PROXY) as HttpURLConnection)
}
