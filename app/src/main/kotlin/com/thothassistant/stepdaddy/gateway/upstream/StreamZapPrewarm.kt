package com.thothassistant.stepdaddy.gateway.upstream

import android.util.Log
import com.thothassistant.stepdaddy.gateway.diagnostics.RuntimeTuneRuntime
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import okhttp3.OkHttpClient
import okhttp3.Request
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong

/**
 * Speeds TiviMate channel changes by warming neighbor channel resolves and the first
 * media segment tip after a successful playlist rewrite. Designed for ONN/low-RAM:
 * low concurrency, short bodies, and cooldown so we do not fight live playback.
 */
class StreamZapPrewarm(
    private val scope: CoroutineScope,
    private val resolve: suspend (channelId: String) -> Unit,
    private val httpClient: OkHttpClient = tipClient(),
) {
    private val lastTouchMs = ConcurrentHashMap<String, Long>()
    private val inFlight = ConcurrentHashMap.newKeySet<String>()
    private val tipInFlight = ConcurrentHashMap.newKeySet<String>()
    private val lastGlobalPrewarmMs = AtomicLong(0L)

    fun onStreamResolved(channelId: String, rewrittenPlaylist: String) {
        prefetchFirstSegmentTip(rewrittenPlaylist)
        scheduleNeighborWarm(channelId)
    }

    fun scheduleNeighborWarm(channelId: String) {
        val neighbors = neighborIds(channelId)
        if (neighbors.isEmpty()) return
        val now = System.currentTimeMillis()
        if (now - lastGlobalPrewarmMs.get() < GLOBAL_GAP_MS) return
        // Never schedule neighbor resolves while upstream slots are already saturated —
        // that is the main ONN path to TiviMate 503 upstream_busy / preview spinners.
        if (RuntimeTuneRuntime.upstreamFetchLimiter.inFlight > 0) {
            Log.d(TAG, "neighbor prewarm deferred (upstream inFlight=${RuntimeTuneRuntime.upstreamFetchLimiter.inFlight})")
            return
        }
        lastGlobalPrewarmMs.set(now)
        scope.launch {
            for (neighbor in neighbors) {
                if (RuntimeTuneRuntime.upstreamFetchLimiter.inFlight > 0) {
                    Log.d(TAG, "neighbor prewarm stop mid-walk (upstream busy)")
                    break
                }
                warmChannel(neighbor, reason = "neighbor_of_$channelId")
                delay(NEIGHBOR_STAGGER_MS)
            }
        }
    }

    suspend fun warmChannelList(channelIds: List<String>, staggerMs: Long = BOOT_STAGGER_MS) {
        for (id in channelIds) {
            warmChannel(id, reason = "boot_prewarm")
            if (staggerMs > 0L) delay(staggerMs)
        }
    }

    private suspend fun warmChannel(channelId: String, reason: String) {
        val id = channelId.trim()
        if (id.isEmpty()) return
        val now = System.currentTimeMillis()
        val last = lastTouchMs[id] ?: 0L
        if (now - last < CHANNEL_COOLDOWN_MS) return
        if (!inFlight.add(id)) return
        try {
            resolve(id)
            lastTouchMs[id] = System.currentTimeMillis()
            Log.d(TAG, "prewarm ok channel=$id ($reason)")
        } catch (exc: Exception) {
            Log.d(TAG, "prewarm skip channel=$id ($reason): ${exc.message}")
        } finally {
            inFlight.remove(id)
        }
    }

    private fun prefetchFirstSegmentTip(playlist: String) {
        val media = playlist.lineSequence()
            .map { it.trim() }
            .firstOrNull { it.isNotEmpty() && !it.startsWith("#") }
            ?.substringBefore('|')
            .orEmpty()
        if (media.isEmpty()) return
        if (!media.startsWith("http://127.0.0.1:") && !media.startsWith("http://localhost:")) {
            // Only tip-warm gateway proxy URLs — never hammer upstream CDN directly.
            return
        }
        if (!tipInFlight.add(media)) return
        scope.launch {
            try {
                val request = Request.Builder().url(media).get().build()
                httpClient.newCall(request).execute().use { response ->
                    response.body?.source()?.let { source ->
                        var read = 0L
                        val buf = okio.Buffer()
                        while (read < TIP_BYTES && !source.exhausted()) {
                            val n = source.read(buf, 8_192L)
                            if (n <= 0L) break
                            read += n
                        }
                        buf.clear()
                    }
                }
            } catch (exc: Exception) {
                Log.d(TAG, "segment tip warm skipped: ${exc.message}")
            } finally {
                tipInFlight.remove(media)
            }
        }
    }

    companion object {
        private const val TAG = "StreamZapPrewarm"
        private const val CHANNEL_COOLDOWN_MS = 45_000L
        private const val GLOBAL_GAP_MS = 1_500L
        private const val NEIGHBOR_STAGGER_MS = 1_200L
        const val BOOT_STAGGER_MS = 2_000L
        private const val TIP_BYTES = 96L * 1024L

        fun neighborIds(channelId: String): List<String> {
            val n = channelId.toIntOrNull() ?: return emptyList()
            if (n <= 0) return emptyList()
            // Immediate ±1 only — ±2 was saturating the 2-slot upstream semaphore on ONN.
            return listOf(n - 1, n + 1)
                .filter { it > 0 }
                .map { it.toString() }
                .distinct()
        }

        private fun tipClient(): OkHttpClient =
            OkHttpClient.Builder()
                .connectTimeout(4, TimeUnit.SECONDS)
                .readTimeout(8, TimeUnit.SECONDS)
                .callTimeout(10, TimeUnit.SECONDS)
                .followRedirects(true)
                .followSslRedirects(true)
                .build()
    }
}
