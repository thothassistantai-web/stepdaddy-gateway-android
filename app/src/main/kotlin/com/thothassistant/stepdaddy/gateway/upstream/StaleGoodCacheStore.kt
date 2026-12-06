package com.thothassistant.stepdaddy.gateway.upstream

import android.content.Context
import android.util.Log
import com.thothassistant.stepdaddy.gateway.model.UpstreamManifest
import org.json.JSONObject

/**
 * Persists recently-good rewritten playlists and upstream manifests so outage mode
 * can still serve playable HLS after process restarts or memory cache eviction.
 */
class StaleGoodCacheStore(context: Context) {
    private val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    fun loadStream(cacheKey: String, maxAgeMs: Long): DiskStreamEntry? {
        val raw = prefs.getString(streamKey(cacheKey), null) ?: return null
        return runCatching {
            val row = JSONObject(raw)
            val savedAtMs = row.getLong("saved_at")
            if (System.currentTimeMillis() - savedAtMs > maxAgeMs) {
                return null
            }
            DiskStreamEntry(
                savedAtMs = savedAtMs,
                playlist = row.getString("playlist"),
            )
        }.getOrNull()
    }

    fun saveStream(cacheKey: String, channelId: String, playlist: String) {
        val payload = JSONObject()
            .put("saved_at", System.currentTimeMillis())
            .put("channel_id", channelId)
            .put("playlist", playlist)
        val now = System.currentTimeMillis()
        prefs.edit()
            .putString(streamKey(cacheKey), payload.toString())
            .putLong(savedAtKey(streamKey(cacheKey)), now)
            .putLong(lastSuccessKey(channelId), now)
            .apply()
        trimToMaxEntries()
    }

    fun loadUpstream(channelId: String, maxAgeMs: Long): DiskUpstreamEntry? {
        val raw = prefs.getString(upstreamKey(channelId), null) ?: return null
        return runCatching {
            val row = JSONObject(raw)
            val savedAtMs = row.getLong("saved_at")
            if (System.currentTimeMillis() - savedAtMs > maxAgeMs) {
                return null
            }
            DiskUpstreamEntry(
                savedAtMs = savedAtMs,
                manifest = UpstreamManifest(
                    playlistText = row.getString("playlist_text"),
                    masterUrl = row.getString("master_url"),
                    refererHost = row.getString("referer_host"),
                ),
            )
        }.getOrNull()
    }

    fun saveUpstream(channelId: String, manifest: UpstreamManifest) {
        val payload = JSONObject()
            .put("saved_at", System.currentTimeMillis())
            .put("playlist_text", manifest.playlistText)
            .put("master_url", manifest.masterUrl)
            .put("referer_host", manifest.refererHost)
        val now = System.currentTimeMillis()
        prefs.edit()
            .putString(upstreamKey(channelId), payload.toString())
            .putLong(savedAtKey(upstreamKey(channelId)), now)
            .putLong(lastSuccessKey(channelId), now)
            .apply()
        trimToMaxEntries()
    }

    fun entryCount(): Int {
        return prefs.all.keys.count { it.startsWith("stream:") || it.startsWith("upstream:") }
    }

    fun lastSuccessMs(channelId: String): Long? {
        val ts = prefs.getLong(lastSuccessKey(channelId), 0L)
        return ts.takeIf { it > 0L }
    }

    /** Channels with a recent good resolve, newest first (boot warmup seed list). */
    fun recentChannelIds(limit: Int, maxAgeMs: Long = GatewayConfig.STALE_DISK_TTL_MS): List<String> {
        val now = System.currentTimeMillis()
        return prefs.all.entries
            .asSequence()
            .filter { it.key.startsWith("last_ok:") }
            .mapNotNull { e -> (e.value as? Long)?.let { e.key.removePrefix("last_ok:") to it } }
            .filter { now - it.second <= maxAgeMs }
            .sortedByDescending { it.second }
            .map { it.first }
            .take(limit)
            .toList()
    }

    fun purgeExpired(maxAgeMs: Long) {
        val now = System.currentTimeMillis()
        val editor = prefs.edit()
        var removed = 0
        for ((key, value) in prefs.all) {
            if (!key.startsWith("stream:") && !key.startsWith("upstream:")) continue
            val savedAt = savedAtOf(key, value) ?: continue
            if (now - savedAt > maxAgeMs) {
                editor.remove(key)
                editor.remove(savedAtKey(key))
                removed++
            }
        }
        editor.apply()
        if (removed > 0) {
            Log.d(TAG, "Purged $removed expired disk stale entries")
        }
    }

    private fun trimToMaxEntries() {
        val all = prefs.all
        val entryKeys = all.keys.filter { it.startsWith("stream:") || it.startsWith("upstream:") }
        val total = entryKeys.size
        if (total <= GatewayConfig.STALE_DISK_MAX_ENTRIES) return

        // Rank by the small `ts:` sidecar longs — parsing every 100–250KB playlist JSON on each
        // save was a boot-time GC storm (heap ~147MB, 5s pauses on S21/ONN).
        val ranked = entryKeys.mapNotNull { key ->
            savedAtOf(key, all[key])?.let { key to it }
        }.sortedBy { it.second }

        val editor = prefs.edit()
        val toRemove = total - GatewayConfig.STALE_DISK_MAX_ENTRIES
        ranked.take(toRemove).forEach { (key, _) ->
            editor.remove(key)
            editor.remove(savedAtKey(key))
        }
        editor.apply()
        Log.d(TAG, "Trimmed $toRemove oldest disk stale entries (cap=${GatewayConfig.STALE_DISK_MAX_ENTRIES})")
    }

    private fun savedAtOf(key: String, value: Any?): Long? {
        val sidecar = prefs.getLong(savedAtKey(key), 0L)
        if (sidecar > 0L) return sidecar
        return runCatching { JSONObject(value as String).getLong("saved_at") }.getOrNull()
    }

    private fun savedAtKey(entryKey: String): String = "ts:$entryKey"

    private fun streamKey(cacheKey: String): String = "stream:$cacheKey"

    private fun upstreamKey(channelId: String): String = "upstream:$channelId"

    private fun lastSuccessKey(channelId: String): String = "last_ok:$channelId"

    data class DiskStreamEntry(
        val savedAtMs: Long,
        val playlist: String,
    )

    data class DiskUpstreamEntry(
        val savedAtMs: Long,
        val manifest: UpstreamManifest,
    )

    companion object {
        private const val TAG = "StaleGoodCache"
        private const val PREFS_NAME = "stepdaddy_stale_good"
    }
}
