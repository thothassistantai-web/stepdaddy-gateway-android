package com.thothassistant.stepdaddy.gateway.turnstile

import android.annotation.SuppressLint
import android.app.Presentation
import android.content.Context
import android.graphics.PixelFormat
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.ImageReader
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.View
import android.view.ViewGroup
import android.webkit.CookieManager
import android.webkit.JavascriptInterface
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient

/**
 * One off-screen Turnstile solve. Must be created and driven on the main thread.
 *
 * Rendering surface, in order of preference:
 * 1. A PRIVATE [VirtualDisplay] backed by an [ImageReader] owned by this app, hosting a
 *    [Presentation] (TYPE_PRIVATE_PRESENTATION). Never composited to the physical screen and
 *    needs no SYSTEM_ALERT_WINDOW / overlay permission.
 * 2. A detached WebView laid out manually (no window at all).
 */
internal class HeadlessTurnstileSession(
    private val appContext: Context,
    private val listener: Listener,
) {
    interface Listener {
        fun onToken(token: String, cookies: Map<String, String>, userAgent: String)
        fun onRedeem(status: Int, body: String, token: String, cookies: Map<String, String>, userAgent: String)
        fun onRedeemError(message: String, token: String, cookies: Map<String, String>, userAgent: String)
        fun onError(message: String)
    }

    private val main = Handler(Looper.getMainLooper())
    private var imageReader: ImageReader? = null
    private var virtualDisplay: VirtualDisplay? = null
    private var presentation: Presentation? = null
    private var webView: WebView? = null
    @Volatile
    private var finished = false
    var surfaceMode: String = "none"
        private set

    @SuppressLint("SetJavaScriptEnabled", "JavascriptInterface")
    fun start(html: String, baseUrl: String) {
        check(Looper.myLooper() == Looper.getMainLooper()) { "HeadlessTurnstileSession must start on main" }
        val view = createWebViewOnHiddenSurface()
        webView = view
        val settings = view.settings
        settings.javaScriptEnabled = true
        settings.domStorageEnabled = true
        settings.mediaPlaybackRequiresUserGesture = true
        settings.cacheMode = WebSettings.LOAD_DEFAULT
        settings.loadsImagesAutomatically = true
        CookieManager.getInstance().setAcceptCookie(true)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
            CookieManager.getInstance().setAcceptThirdPartyCookies(view, true)
        }
        view.webViewClient = object : WebViewClient() {
            @Deprecated("Deprecated in Java")
            override fun shouldOverrideUrlLoading(view: WebView?, url: String?): Boolean {
                // Never navigate away from the harness (keeps the dembed player page from loading).
                return true
            }
        }
        view.addJavascriptInterface(Bridge(baseUrl, settings.userAgentString.orEmpty()), TurnstileHarnessHtml.JS_BRIDGE)
        view.onResume()
        view.resumeTimers()
        view.loadDataWithBaseURL(baseUrl, html, "text/html", "utf-8", null)
        Log.i(TAG, "headless turnstile session started surface=$surfaceMode")
    }

    private fun createWebViewOnHiddenSurface(): WebView {
        runCatching { return createOnPrivateVirtualDisplay() }
            .onFailure { exc ->
                Log.w(TAG, "private virtual display unavailable (${exc.javaClass.simpleName}: ${exc.message}); using detached WebView")
                releaseSurface()
            }
        surfaceMode = "detached"
        val view = WebView(appContext)
        val w = View.MeasureSpec.makeMeasureSpec(SURFACE_W, View.MeasureSpec.EXACTLY)
        val h = View.MeasureSpec.makeMeasureSpec(SURFACE_H, View.MeasureSpec.EXACTLY)
        view.measure(w, h)
        view.layout(0, 0, SURFACE_W, SURFACE_H)
        return view
    }

    private fun createOnPrivateVirtualDisplay(): WebView {
        val dm = appContext.getSystemService(DisplayManager::class.java)
            ?: error("no DisplayManager")
        val reader = ImageReader.newInstance(SURFACE_W, SURFACE_H, PixelFormat.RGBA_8888, 2)
        imageReader = reader
        // Drain frames immediately — nothing is ever shown or stored.
        reader.setOnImageAvailableListener({ r -> runCatching { r.acquireLatestImage()?.close() } }, main)
        // flags = 0 → private display: only this app can put windows on it; not mirrored anywhere.
        val display = dm.createVirtualDisplay(
            "stepdaddy-turnstile",
            SURFACE_W,
            SURFACE_H,
            SURFACE_DPI,
            reader.surface,
            0,
        ) ?: error("createVirtualDisplay returned null")
        virtualDisplay = display
        // Private display → Presentation picks TYPE_PRIVATE_PRESENTATION itself (no overlay permission).
        val p = Presentation(appContext, display.display)
        val view = WebView(p.context)
        p.setContentView(
            view,
            ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT),
        )
        p.show()
        presentation = p
        surfaceMode = "private_virtual_display"
        return view
    }

    fun destroy() {
        finished = true
        val view = webView
        webView = null
        runCatching {
            view?.stopLoading()
            view?.removeJavascriptInterface(TurnstileHarnessHtml.JS_BRIDGE)
            view?.loadUrl("about:blank")
            view?.destroy()
        }
        releaseSurface()
    }

    private fun releaseSurface() {
        runCatching { presentation?.dismiss() }
        presentation = null
        runCatching { virtualDisplay?.release() }
        virtualDisplay = null
        runCatching { imageReader?.close() }
        imageReader = null
    }

    private fun cookiesFor(url: String): Map<String, String> {
        val raw = runCatching { CookieManager.getInstance().getCookie(url) }.getOrNull().orEmpty()
        if (raw.isBlank()) return emptyMap()
        return raw.split(';').mapNotNull { part ->
            val idx = part.indexOf('=')
            if (idx <= 0) return@mapNotNull null
            part.substring(0, idx).trim() to part.substring(idx + 1).trim()
        }.toMap()
    }

    /** Called on the JavaBridge thread; hop to main before touching the session. */
    private inner class Bridge(private val baseUrl: String, private val userAgent: String) {
        @JavascriptInterface
        fun onToken(token: String, unused1: String, unused2: String) {
            main.post {
                if (finished) return@post
                listener.onToken(token, cookiesFor(baseUrl), userAgent)
            }
        }

        @JavascriptInterface
        fun onRedeem(status: String, body: String, token: String) {
            main.post {
                if (finished) return@post
                listener.onRedeem(status.toIntOrNull() ?: 0, body, token, cookiesFor(baseUrl), userAgent)
            }
        }

        @JavascriptInterface
        fun onRedeemError(message: String, token: String, unused: String) {
            main.post {
                if (finished) return@post
                listener.onRedeemError(message, token, cookiesFor(baseUrl), userAgent)
            }
        }

        @JavascriptInterface
        fun onError(message: String, unused1: String, unused2: String) {
            main.post {
                if (finished) return@post
                listener.onError(message)
            }
        }
    }

    companion object {
        private const val TAG = "HeadlessTurnstile"
        private const val SURFACE_W = 400
        private const val SURFACE_H = 640
        private const val SURFACE_DPI = 160
    }
}
