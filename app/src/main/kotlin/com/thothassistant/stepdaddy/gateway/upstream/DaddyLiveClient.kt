package com.thothassistant.stepdaddy.gateway.upstream

import android.content.Context
import android.util.Log
import com.thothassistant.stepdaddy.gateway.FireMemoryGuard
import com.thothassistant.stepdaddy.gateway.GatewayEnvironment
import com.thothassistant.stepdaddy.gateway.diagnostics.RuntimeTuneRuntime
import com.thothassistant.stepdaddy.gateway.epg.EpgChannelMapper
import com.thothassistant.stepdaddy.gateway.epg.IptvOrgNameIndex
import com.thothassistant.stepdaddy.gateway.epg.TvgIdResolver
import com.thothassistant.stepdaddy.gateway.model.Channel
import com.thothassistant.stepdaddy.gateway.model.UpstreamChannelRow
import com.thothassistant.stepdaddy.gateway.model.UpstreamManifest
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.serialization.json.Json
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.net.URL
import kotlin.math.min
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

class DaddyLiveClient(
    private val environment: GatewayEnvironment,
    private val epgChannelMapper: EpgChannelMapper? = null,
    private val tvgIdResolver: TvgIdResolver? = null,
    private val logoResolver: LogoResolver? = null,
    private val channelMetaStore: ChannelMetaStore? = null,
    resportzParser: ResportzParser? = null,
    private val client: OkHttpClient = ResportzParser.defaultClient(),
    context: Context,
) {
    private val appContext = context.applicationContext
    private val fireLite = FireMemoryGuard.deferHeavyBootWork(appContext)
    private val prefs = context.getSharedPreferences("stepdaddy_channels", Context.MODE_PRIVATE)
    private val staleGoodCacheStore = StaleGoodCacheStore(context)
    private val channelNameOverrides = ChannelNameOverrides(context)
    private val mirrorLatencyTracker = MirrorLatencyTracker()
    /** Per in-flight hub acquire: set true when Turnstile path released the slot early. */
    private val hubSlotReleaseFlags = ArrayDeque<java.util.concurrent.atomic.AtomicBoolean>()
    private val hubSlotReleaseLock = Any()

    private val resportzParser: ResportzParser =
        resportzParser ?: ResportzParser(
            mirrorLatencyTracker = mirrorLatencyTracker,
            // Never render dembed as a top-level WebView ("only works when embedded" overlay).
            turnstileTicketProvider = UnavailableTurnstileTicketProvider,
            beforeTurnstileObtain = { releaseUpstreamSlotForTurnstile() },
        )
    private val json = Json { ignoreUnknownKeys = true }
    private val refreshScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val loadMutex = Mutex()
    private val cacheMutex = Mutex()
    private val healingLock = Any()
    private val upstreamFetchSem = RuntimeTuneRuntime.upstreamFetchLimiter
    private val zapPrewarm = StreamZapPrewarm(
        scope = refreshScope,
        resolve = { channelId ->
            resolveStream(
                channelId,
                useProxy = true,
                apiUrl = environment.loopbackBase(),
            )
        },
    )
    @Volatile
    private var refreshInFlight = false
    private val streamCache = mutableMapOf<String, CachedManifest>()
    private val staleStreamCache = mutableMapOf<String, CachedManifest>()
    private val upstreamCache = mutableMapOf<String, CachedUpstream>()
    /** Singleflight keys for background playlist soft-refresh. */
    private val streamRefreshInFlight = ConcurrentHashMap<String, Boolean>()
    private val channelEmbedUrls = mutableMapOf<String, String>()
    private val deadMirrors = mutableMapOf<String, Long>()
    private val mirrorFailureCounts = mutableMapOf<String, Int>()
    private val mirrorRetryAfterMs = mutableMapOf<String, Long>()
    private val channelMirrorCooldowns = ChannelMirrorCooldowns()
    private val streamFailures = mutableMapOf<String, Int>()
    private val invalidateCooldownUntilMs = mutableMapOf<String, Long>()
    private val healingLog = ArrayDeque<String>(GatewayConfig.HEALING_LOG_MAX)
    @Volatile
    private var lastHealingAction: String = "none"
    @Volatile
    private var outageModeUntilMs: Long = 0L
    @Volatile
    private var consecutiveOutageOpens: Int = 0
    @Volatile
    private var lastServedFromStaleCache: Boolean = false
    @Volatile
    private var lastUpstreamSuccessMs: Long = 0L
    @Volatile
    private var lastCanarySnapshot: CanarySnapshot = CanarySnapshot()
    @Volatile
    private var streamCacheHits: Long = 0L
    @Volatile
    private var streamCacheMisses: Long = 0L
    @Volatile
    private var lastMaintenanceMs: Long = 0L
    /** Half-open: allow one recovery probe while outage backoff is still armed. */
    @Volatile
    private var breakerHalfOpen: Boolean = false
    private val errorClassCounts = ConcurrentHashMap<String, Long>()

    @Volatile
    var channels: List<Channel> = emptyList()
        private set

    @Volatile
    private var channelRevision: Int = 0

    @Volatile
    var activeBaseUrl: String = environment.effectiveDlhdBaseUrl()
        private set

    private var lastChannelRefreshMs: Long = 0L
    private val initialLoadGate = CompletableDeferred<Unit>()

    fun channelRevision(): Int = channelRevision

    /**
     * Re-apply [EpgChannelMapper] id/name overrides onto the in-memory channel list so
     * playlist/EPG consumers see the new tvg-id without a full DaddyLive re-fetch.
     */
    fun applyEpgOverrides(): Int {
        val mapper = epgChannelMapper ?: return 0
        val current = channels
        if (current.isEmpty()) return 0
        var updated = 0
        val next = current.map { channel ->
            val override = mapper.tvgIdFor(channel.id, channel.name)?.trim().orEmpty()
            if (override.isEmpty() || override == channel.tvgId?.trim()) return@map channel
            updated++
            channel.copy(tvgId = override)
        }
        if (updated > 0) {
            channels = next
            channelRevision += 1
            saveDiskCache()
            Log.i(TAG, "EPG overrides applied to $updated DaddyLive channels")
        }
        return updated
    }

    suspend fun awaitInitialLoad() {
        initialLoadGate.await()
    }

    init {
        // Fast path: serve disk-cached channels before HTTP listen (async load blocked boot for seconds).
        loadDiskCache()
        initialLoadGate.complete(Unit)
        refreshScope.launch {
            staleGoodCacheStore.purgeExpired(GatewayConfig.STALE_DISK_TTL_MS)
            if (fireLite) {
                // Fire Stick: logo enrich allocates a full channel-list copy and trips LMK.
                Log.i(TAG, "Skipping logo enrich on Fire Stick")
                return@launch
            }
            runCatching {
                logoResolver?.awaitLoaded(120_000L)
                enrichCachedChannelsQuietly()
            }.onFailure { exc ->
                Log.d(TAG, "Deferred logo enrich skipped: ${exc.message}")
            }
        }
    }

    /** Drop stream/upstream caches under LMK pressure (Fire Stick). */
    fun releaseMemoryCaches() {
        synchronized(healingLock) {
            streamCache.clear()
            staleStreamCache.clear()
            upstreamCache.clear()
        }
    }

    suspend fun reEnrichLogos(): CatalogLogoEnricher.Result {
        loadMutex.withLock {
            val enricher = catalogLogoEnricher() ?: return CatalogLogoEnricher.Result(0, 0, 0)
            val (enriched, result) = enricher.enrichChannels(channels)
            if (result.assigned > 0) {
                channels = enriched
                channelRevision++
                saveDiskCache()
            }
            return result
        }
    }

    private fun enrichCachedChannelsQuietly() {
        val enricher = catalogLogoEnricher() ?: return
        val (enriched, result) = enricher.enrichChannels(channels)
        if (result.assigned > 0) {
            channels = enriched
            channelRevision++
            saveDiskCache()
        }
    }

    private fun catalogLogoEnricher(): CatalogLogoEnricher? {
        if (logoResolver == null) return null
        return CatalogLogoEnricher(logoResolver, channelMetaStore)
    }

    fun streamFetchTimeoutMs(): Long =
        if (isGlobalOutageActive()) {
            GatewayConfig.OUTAGE_STREAM_FETCH_TIMEOUT_MS
        } else {
            GatewayConfig.STREAM_FETCH_TIMEOUT_MS
        }

    fun scheduleChannelRefresh(force: Boolean = false, onComplete: (() -> Unit)? = null) {
        if (refreshInFlight && !force) {
            return
        }
        refreshScope.launch {
            refreshInFlight = true
            try {
                runCatching { ensureChannels(force = force) }
                    .onSuccess {
                        onComplete?.invoke()
                        schedulePrewarmDelayed()
                    }
                    .onFailure { exc -> Log.w(TAG, "Channel refresh failed", exc) }
            } finally {
                refreshInFlight = false
            }
        }
    }

    fun schedulePrewarmDelayed() {
        refreshScope.launch {
            // ONN/memory-lite: wait for steady-state so boot LMK window is clear.
            delay(if (fireLite) 45_000L else 5_000L)
            schedulePrewarm()
        }
    }

    fun schedulePrewarm() {
        refreshScope.launch {
            val ids = if (fireLite) {
                GatewayConfig.PREWARM_CHANNEL_IDS_LITE
            } else {
                GatewayConfig.PREWARM_CHANNEL_IDS
            }
            val stagger = if (fireLite) StreamZapPrewarm.BOOT_STAGGER_MS else 400L
            zapPrewarm.warmChannelList(ids, staggerMs = stagger)
        }
    }

    suspend fun ensureChannels(force: Boolean = false) {
        val stale = System.currentTimeMillis() - lastChannelRefreshMs > GatewayConfig.CHANNEL_REFRESH_INTERVAL_MS
        if (!force && channels.isNotEmpty() && !stale) {
            return
        }
        loadMutex.withLock {
            if (!force && channels.isNotEmpty() && !stale) {
                return
            }
            val loaded = loadChannelsFromUpstream()
            if (loaded.isNotEmpty()) {
                val enricher = catalogLogoEnricher()
                channels = if (enricher != null) {
                    enricher.enrichChannels(loaded).first
                } else {
                    loaded
                }
                channelRevision++
                lastChannelRefreshMs = System.currentTimeMillis()
                saveDiskCache()
            }
        }
    }

    suspend fun resolveStream(
        channelId: String,
        useProxy: Boolean = false,
        apiUrl: String = "",
    ): String {
        val now = System.currentTimeMillis()
        val cacheKey = "$channelId:${if (useProxy) 1 else 0}:$apiUrl"
        cacheMutex.withLock {
            val cached = streamCache[cacheKey]
            if (cached != null) {
                val ttl = HlsPlaylistKind.cacheTtlMs(
                    cached.rewrittenPlaylist,
                    GatewayConfig.STREAM_CACHE_TTL_MS,
                )
                if (now - cached.savedAtMs < ttl) {
                    streamCacheHits++
                    return cached.rewrittenPlaylist
                }
            }
        }
        streamCacheMisses++
        // Stale-while-revalidate: never block the player on hub walks / tiestep 429.
        val soft = cacheMutex.withLock {
            val candidate = streamCache[cacheKey] ?: staleStreamCache[cacheKey]
            if (candidate != null && now - candidate.savedAtMs < GatewayConfig.LIVE_SOFT_SERVE_MS) {
                candidate.rewrittenPlaylist
            } else {
                null
            }
        }
        if (soft != null) {
            scheduleBackgroundStreamRefresh(channelId, useProxy, apiUrl, cacheKey)
            lastServedFromStaleCache = true
            return soft
        }
        // Prefer stale-good early when mirrors are already known-dead / cooling (fewer TiviMate spinners).
        if (isGlobalOutageActive() || likelyUpstreamDegraded()) {
            serveStaleStreamFromCaches(cacheKey, channelId, now)?.let { return it }
        }
        try {
            return resolveStreamSync(channelId, useProxy, apiUrl, cacheKey)
        } catch (exc: TimeoutCancellationException) {
            // withTimeout throws TimeoutCancellationException (a CancellationException).
            // Prefer last-good playlist over a TiviMate 504 spinner/stuck-frame storm.
            serveStaleStreamFromCaches(cacheKey, channelId, now)?.let { return it }
            throw exc
        } catch (exc: CancellationException) {
            throw exc
        } catch (exc: Exception) {
            serveStaleStreamFromCaches(cacheKey, channelId, now)?.let { return it }
            throw exc
        }
    }

    /**
     * Last-good rewritten playlist for [channelId] when a live resolve timed out at the
     * route layer. Returns null when no in-window memory/disk stale entry exists.
     */
    suspend fun tryStaleStreamPlaylist(
        channelId: String,
        useProxy: Boolean = false,
        apiUrl: String = "",
    ): String? {
        val cacheKey = "$channelId:${if (useProxy) 1 else 0}:$apiUrl"
        return serveStaleStreamFromCaches(cacheKey, channelId, System.currentTimeMillis())
    }

    private suspend fun resolveStreamSync(
        channelId: String,
        useProxy: Boolean,
        apiUrl: String,
        cacheKey: String,
    ): String {
        val manifest = fetchManifestWithMirrors(channelId)
        val rewritten = M3u8Rewriter.rewrite(
            manifest.playlistText,
            manifest.masterUrl,
            refererHost = manifest.refererHost,
            useProxy = useProxy,
            apiUrl = apiUrl,
            segmentReferer = embedReferer(manifest.refererHost),
        )
        val savedAt = System.currentTimeMillis()
        cacheMutex.withLock {
            val entry = CachedManifest(savedAt, rewritten)
            streamCache[cacheKey] = entry
            staleStreamCache[cacheKey] = entry
        }
        staleGoodCacheStore.saveStream(cacheKey, channelId, rewritten)
        lastUpstreamSuccessMs = savedAt
        lastServedFromStaleCache = false
        if (useProxy && apiUrl.isNotBlank()) {
            zapPrewarm.onStreamResolved(channelId, rewritten)
        }
        return rewritten
    }

    private fun scheduleBackgroundStreamRefresh(
        channelId: String,
        useProxy: Boolean,
        apiUrl: String,
        cacheKey: String,
    ) {
        if (streamRefreshInFlight.putIfAbsent(cacheKey, true) != null) return
        refreshScope.launch {
            try {
                resolveStreamSync(channelId, useProxy, apiUrl, cacheKey)
                recordHealingAction("soft_refresh_ok $channelId")
            } catch (exc: Exception) {
                if (exc !is CancellationException) {
                    Log.d(TAG, "soft_refresh failed channel=$channelId: ${exc.message}")
                }
            } finally {
                streamRefreshInFlight.remove(cacheKey)
            }
        }
    }

    private suspend fun fetchManifestWithMirrors(channelId: String): UpstreamManifest {
        val now = System.currentTimeMillis()
        var masterBound: CachedUpstream? = null
        cacheMutex.withLock {
            val cached = upstreamCache[channelId]
            if (cached != null) {
                val ttl = HlsPlaylistKind.cacheTtlMs(
                    cached.manifest.playlistText,
                    GatewayConfig.UPSTREAM_CACHE_TTL_MS,
                )
                if (now - cached.savedAtMs < ttl) {
                    return cached.manifest
                }
            }
            if (
                cached != null &&
                cached.manifest.masterUrl.isNotBlank() &&
                now - cached.boundAtMs < GatewayConfig.UPSTREAM_MASTER_BIND_TTL_MS
            ) {
                masterBound = cached
            }
        }
        // Cheap path: re-GET the CDN m3u8 so MEDIA-SEQUENCE advances without tiestep/hub HTML.
        masterBound?.let { bound ->
            val refreshed = runCatching {
                resportzParser.refreshFromMasterUrl(bound.manifest)
            }.onFailure { exc ->
                if (exc is CancellationException) throw exc
                Log.d(TAG, "master-refresh failed channel=$channelId: ${exc.message}")
            }.getOrNull()
            if (refreshed != null) {
                val savedAt = System.currentTimeMillis()
                cacheMutex.withLock {
                    upstreamCache[channelId] = CachedUpstream(
                        savedAtMs = savedAt,
                        manifest = refreshed,
                        boundAtMs = bound.boundAtMs,
                    )
                }
                lastUpstreamSuccessMs = savedAt
                lastServedFromStaleCache = false
                return refreshed
            }
            // Master URL died (403/404/token) — drop body+bind so full resolve can replace it.
            cacheMutex.withLock {
                upstreamCache.remove(channelId)
            }
            resportzParser.clearWinningEmbed(channelId)
            recordHealingAction("master_refresh_miss $channelId")
        }
        if (isGlobalOutageActive()) {
            serveStaleUpstreamFromCaches(channelId, now)?.let { return it }
        }
        // Soft-serve / fail-fast when hub slots or Turnstile WebView are already busy —
        // do not queue 18s behind a 40–70s poll_timeout.
        val hubLimit = GatewayConfig.UPSTREAM_FETCH_MAX_CONCURRENT
        val turnstileBusy = RuntimeTuneRuntime.turnstileLimiter.inFlight > 0
        if (upstreamFetchSem.inFlight >= hubLimit || turnstileBusy) {
            serveStaleUpstreamFromCaches(channelId, now)?.let {
                recordHealingAction(
                    if (turnstileBusy) "soft_serve_turnstile_pending $channelId"
                    else "soft_serve_upstream_busy $channelId",
                )
                return it
            }
        }
        val acquired = upstreamFetchSem.tryAcquire(
            limit = { GatewayConfig.UPSTREAM_FETCH_MAX_CONCURRENT },
            waitMs = GatewayConfig.UPSTREAM_FETCH_WAIT_MS,
        )
        if (!acquired) {
            serveStaleUpstreamFromCaches(channelId, now)?.let {
                recordHealingAction("soft_serve_upstream_busy $channelId")
                return it
            }
            throw IllegalStateException("upstream_busy")
        }
        val releasedEarly = java.util.concurrent.atomic.AtomicBoolean(false)
        synchronized(hubSlotReleaseLock) { hubSlotReleaseFlags.addLast(releasedEarly) }
        return try {
            fetchManifestWithMirrorsInner(channelId, now)
        } finally {
            synchronized(hubSlotReleaseLock) { hubSlotReleaseFlags.remove(releasedEarly) }
            if (!releasedEarly.get()) {
                upstreamFetchSem.release()
            }
        }
    }

    /** Called from ResportzParser immediately before WebView Turnstile obtain. */
    private fun releaseUpstreamSlotForTurnstile() {
        val flag = synchronized(hubSlotReleaseLock) { hubSlotReleaseFlags.lastOrNull() } ?: return
        if (flag.compareAndSet(false, true)) {
            upstreamFetchSem.release()
            recordHealingAction("upstream_slot_released_for_turnstile")
            Log.i(TAG, "Released upstream hub slot before Turnstile WebView")
        }
    }

    private suspend fun fetchManifestWithMirrorsInner(
        channelId: String,
        startedAtMs: Long,
    ): UpstreamManifest {
        val mirrors = orderedMirrorUrls()
        if (
            GatewayConfig.HEDGED_MIRROR_RACE_ENABLED &&
            !isGlobalOutageActive() &&
            mirrors.size >= 2
        ) {
            val hedged = tryHedgedMirrorRace(channelId, mirrors.take(2), startedAtMs)
            if (hedged != null) {
                return hedged
            }
            // Hedged race missed — prefer stale-good over a long serial walk when LTE is wedged.
            serveStaleUpstreamFromCaches(channelId, System.currentTimeMillis())?.let { return it }
        }
        return fetchManifestSerial(channelId, mirrors, startedAtMs)
    }

    private suspend fun tryHedgedMirrorRace(
        channelId: String,
        mirrors: List<String>,
        startedAtMs: Long,
    ): UpstreamManifest? = coroutineScope {
        val elapsed = System.currentTimeMillis() - startedAtMs
        val remaining = streamFetchTimeoutMs() - elapsed
        val raceBudget = minOf(
            GatewayConfig.HEDGED_MIRROR_RACE_TIMEOUT_MS,
            remaining,
            mirrorAttemptTimeoutMs(),
        )
        if (raceBudget <= 500L) return@coroutineScope null

        val eligible = mirrors.filter {
            !isMirrorBlocked(it) &&
                !isMirrorDead(it) &&
                !isMirrorCoolingDown(it) &&
                !channelMirrorCooldowns.isCoolingDown(channelId, it)
        }
        // Need two live mirrors; never hedge against DNS-dead / blocked hosts.
        if (eligible.size < 2) return@coroutineScope null

        val winner = CompletableDeferred<UpstreamManifest>()
        val jobs = eligible.take(2).map { baseUrl ->
            async {
                val mirrorKey = baseUrl.trimEnd('/')
                val attemptStarted = System.nanoTime()
                try {
                    val manifest = withTimeout(raceBudget) {
                        if (isDaddyLiveMirror(baseUrl)) {
                            resportzParser.fetchManifest(
                                channelId,
                                baseUrl,
                                embedUrlForChannel(channelId, baseUrl),
                            )
                        } else {
                            error("Non-DaddyLive mirrors not implemented in MVP: $baseUrl")
                        }
                    }
                    val latencyMs = (System.nanoTime() - attemptStarted) / 1_000_000L
                    mirrorLatencyTracker.recordMirrorSuccess(baseUrl, latencyMs)
                    markMirrorAlive(baseUrl)
                    channelMirrorCooldowns.clear(channelId, baseUrl)
                    activeBaseUrl = baseUrl
                    clearGlobalOutageIfOpen()
                    val savedAt = System.currentTimeMillis()
                    cacheMutex.withLock {
                        upstreamCache[channelId] = CachedUpstream(savedAt, manifest)
                    }
                    staleGoodCacheStore.saveUpstream(channelId, manifest)
                    lastUpstreamSuccessMs = savedAt
                    if (!winner.isCompleted) {
                        winner.complete(manifest)
                    }
                    manifest
                } catch (exc: TimeoutCancellationException) {
                    mirrorLatencyTracker.recordMirrorFailure(baseUrl)
                    Log.d(TAG, "Hedged mirror timeout for $channelId on $mirrorKey")
                    null
                } catch (exc: CancellationException) {
                    throw exc
                } catch (exc: Exception) {
                    mirrorLatencyTracker.recordMirrorFailure(baseUrl)
                    if (DaddyLiveErrorClassifier.isChannelSpecificError(exc)) {
                        channelMirrorCooldowns.recordFailure(channelId, baseUrl)
                    } else if (
                        DaddyLiveErrorClassifier.isConnectivityFailure(exc) ||
                        DaddyLiveErrorClassifier.shouldMarkMirrorDead(exc)
                    ) {
                        markMirrorFailure(baseUrl)
                    }
                    Log.d(TAG, "Hedged mirror failed for $channelId on $mirrorKey: ${exc.message}")
                    null
                }
            }
        }
        val result = withTimeoutOrNull(raceBudget) {
            runCatching { winner.await() }.getOrNull()
        }
        jobs.forEach { it.cancel() }
        result
    }

    private suspend fun fetchManifestSerial(
        channelId: String,
        mirrors: List<String>,
        startedAtMs: Long,
    ): UpstreamManifest {
        var lastError: Exception? = null
        val resportzTimedOut = mutableSetOf<String>()
        var attemptedMirrors = 0
        var connectivityFailures = 0
        for (baseUrl in mirrors) {
            if (isMirrorDead(baseUrl) || isMirrorCoolingDown(baseUrl) ||
                channelMirrorCooldowns.isCoolingDown(channelId, baseUrl)
            ) {
                continue
            }
            attemptedMirrors++
            val mirrorKey = baseUrl.trimEnd('/')
            if (isDaddyLiveMirror(baseUrl) && mirrorKey in resportzTimedOut) {
                continue
            }
            val elapsed = System.currentTimeMillis() - startedAtMs
            val remaining = streamFetchTimeoutMs() - elapsed
            if (remaining <= 500L) {
                break
            }
            val attemptBudget = minOf(mirrorAttemptTimeoutMs(), remaining)
            val attemptStarted = System.nanoTime()
            try {
                val manifest = withTimeout(attemptBudget) {
                    if (isDaddyLiveMirror(baseUrl)) {
                        resportzParser.fetchManifest(
                            channelId,
                            baseUrl,
                            embedUrlForChannel(channelId, baseUrl),
                        )
                    } else {
                        error("Non-DaddyLive mirrors not implemented in MVP: $baseUrl")
                    }
                }
                val latencyMs = (System.nanoTime() - attemptStarted) / 1_000_000L
                mirrorLatencyTracker.recordMirrorSuccess(baseUrl, latencyMs)
                markMirrorAlive(baseUrl)
                channelMirrorCooldowns.clear(channelId, baseUrl)
                activeBaseUrl = baseUrl
                clearGlobalOutageIfOpen()
                val savedAt = System.currentTimeMillis()
                cacheMutex.withLock {
                    upstreamCache[channelId] = CachedUpstream(savedAt, manifest)
                }
                staleGoodCacheStore.saveUpstream(channelId, manifest)
                lastUpstreamSuccessMs = savedAt
                return manifest
            } catch (exc: TimeoutCancellationException) {
                // Must precede CancellationException — TimeoutCancellationException IS one,
                // and rethrowing aborted the mirror walk before stale-good (FUSA 504 storms).
                lastError = exc
                mirrorLatencyTracker.recordMirrorFailure(baseUrl)
                if (isDaddyLiveMirror(baseUrl)) {
                    resportzTimedOut += mirrorKey
                }
                connectivityFailures++
                markMirrorFailure(baseUrl)
                Log.d(TAG, "Mirror timeout for $channelId on $baseUrl (${attemptBudget}ms)")
            } catch (exc: CancellationException) {
                throw exc
            } catch (exc: Exception) {
                lastError = exc
                if (DaddyLiveErrorClassifier.isChannelSpecificError(exc)) {
                    channelMirrorCooldowns.recordFailure(channelId, baseUrl)
                    Log.d(TAG, "Channel-specific failure for $channelId: ${exc.message}")
                    continue
                }
                if (
                    DaddyLiveErrorClassifier.isConnectivityFailure(exc) ||
                    DaddyLiveErrorClassifier.shouldMarkMirrorDead(exc)
                ) {
                    mirrorLatencyTracker.recordMirrorFailure(baseUrl)
                    connectivityFailures++
                    markMirrorFailure(baseUrl)
                    Log.d(TAG, "Mirror failed for $channelId on $baseUrl: ${exc.message}")
                    continue
                }
                Log.d(TAG, "Non-mirror failure for $channelId on $baseUrl: ${exc.message}")
            }
        }
        serveStaleUpstreamFromCaches(channelId, System.currentTimeMillis())?.let { return it }
        throw lastError ?: IllegalStateException(
            if (isGlobalOutageActive()) "upstream_outage" else "No mirrors available for channel $channelId",
        )
    }

    private suspend fun serveStaleStreamFromCaches(
        cacheKey: String,
        channelId: String,
        now: Long,
    ): String? {
        val staleTtl = staleStreamTtlMs()
        cacheMutex.withLock {
            val stale = staleStreamCache[cacheKey]
            if (stale != null && now - stale.savedAtMs < staleTtl) {
                lastServedFromStaleCache = true
                Log.w(TAG, "cache-serve memory channel=$channelId ageMs=${now - stale.savedAtMs}")
                return stale.rewrittenPlaylist
            }
        }
        val disk = staleGoodCacheStore.loadStream(cacheKey, staleTtl)
        if (disk != null) {
            lastServedFromStaleCache = true
            cacheMutex.withLock {
                val entry = CachedManifest(disk.savedAtMs, disk.playlist)
                staleStreamCache[cacheKey] = entry
            }
            Log.w(TAG, "cache-serve disk channel=$channelId ageMs=${now - disk.savedAtMs}")
            recordHealingAction("stale_disk_serve stream $channelId")
            return disk.playlist
        }
        return null
    }

    private suspend fun serveStaleUpstreamFromCaches(channelId: String, now: Long): UpstreamManifest? {
        val staleTtl = upstreamStaleTtlMs()
        cacheMutex.withLock {
            val stale = upstreamCache[channelId]
            if (stale != null && now - stale.savedAtMs < staleTtl) {
                lastServedFromStaleCache = true
                Log.w(TAG, "cache-serve upstream memory channel=$channelId")
                return stale.manifest
            }
        }
        val disk = staleGoodCacheStore.loadUpstream(channelId, staleTtl)
        if (disk != null) {
            lastServedFromStaleCache = true
            cacheMutex.withLock {
                upstreamCache[channelId] = CachedUpstream(disk.savedAtMs, disk.manifest)
            }
            Log.w(TAG, "cache-serve upstream disk channel=$channelId ageMs=${now - disk.savedAtMs}")
            recordHealingAction("stale_disk_serve upstream $channelId")
            return disk.manifest
        }
        return null
    }

    private fun staleStreamTtlMs(): Long =
        if (isGlobalOutageActive()) {
            GatewayConfig.OUTAGE_STALE_GRACE_TTL_MS
        } else {
            GatewayConfig.STALE_STREAM_TTL_MS
        }

    private fun upstreamStaleTtlMs(): Long =
        if (isGlobalOutageActive()) {
            GatewayConfig.OUTAGE_STALE_GRACE_TTL_MS
        } else {
            GatewayConfig.UPSTREAM_STALE_TTL_MS
        }

    private fun mirrorAttemptTimeoutMs(): Long =
        if (isGlobalOutageActive()) {
            GatewayConfig.OUTAGE_MIRROR_ATTEMPT_TIMEOUT_MS
        } else {
            GatewayConfig.MIRROR_ATTEMPT_TIMEOUT_MS
        }

    private suspend fun loadChannelsFromUpstream(): List<Channel> {
        var lastError: Exception? = null
        for (baseUrl in orderedMirrorUrls()) {
            if (isMirrorDead(baseUrl)) continue
            try {
                val rows = fetchChannelRows(baseUrl)
                if (rows.isEmpty()) continue
                markMirrorAlive(baseUrl)
                activeBaseUrl = baseUrl
                return rows.mapNotNull { row ->
                    val id = row.resolvedChannelId()
                    if (id.isBlank() || row.channelName.isBlank()) {
                        return@mapNotNull null
                    }
                    row.resolvedEmbedUrl()?.let { url ->
                        synchronized(healingLock) {
                            channelEmbedUrls[id] = url
                        }
                    }
                    channelFromRow(
                        id,
                        row.channelName,
                        cachedEmbedUrl = row.resolvedEmbedUrl(),
                        fastPath = true,
                    )
                }.sortedWith(GroupTitleResolver.channelComparator())
            } catch (exc: Exception) {
                lastError = exc
                Log.d(TAG, "Channel list failed on $baseUrl: ${exc.message}")
            }
        }
        if (channels.isNotEmpty()) {
            return channels
        }
        throw lastError ?: IllegalStateException("Failed to load channels")
    }

    private suspend fun fetchChannelRows(baseUrl: String): List<UpstreamChannelRow> =
        withContext(Dispatchers.IO) {
            if (!isDaddyLiveMirror(baseUrl)) {
                return@withContext emptyList()
            }
            val request = Request.Builder()
                .url("${baseUrl.trimEnd('/')}/api/channels")
                .header("User-Agent", GatewayConfig.USER_AGENT)
                .header("Referer", "${baseUrl.trimEnd('/')}/")
                .get()
                .build()
            try {
                val body = client.getText(request)
                json.decodeFromString<List<UpstreamChannelRow>>(body)
            } catch (exc: HttpStatusException) {
                if (exc.code != 404 && exc.code != 410) throw exc
                val directory = request.newBuilder().url("${baseUrl.trimEnd('/')}/24-7-channels.php").build()
                DaddyLiveCatalogParser.parse(client.getText(directory), baseUrl).also {
                    check(it.isNotEmpty()) { "Public channel directory contained no channel rows" }
                }
            }
        }

    private fun orderedMirrorUrls(): List<String> =
        MirrorLatencyTracker.orderedMirrorUrls(
            activeBaseUrl = activeBaseUrl,
            dlhdBaseUrl = environment.effectiveDlhdBaseUrl(),
            configuredMirrors = environment.effectiveMirrorUrls(),
            mirrorLatencyMs = mirrorLatencyTracker::mirrorLatencyMs,
            isExcluded = { baseUrl ->
                isMirrorBlocked(baseUrl) ||
                    isMirrorDead(baseUrl) ||
                    isMirrorCoolingDown(baseUrl)
            },
        )

    private fun isMirrorBlocked(baseUrl: String): Boolean {
        val host = runCatching { URL(baseUrl.trimEnd('/')).host.lowercase() }.getOrNull()
            ?: return false
        return GatewayConfig.DADDYLIVE_BLOCKED_HOSTS.any { blocked ->
            host == blocked || host.endsWith(".$blocked")
        }
    }

    fun mirrorStatsSnapshot(): MirrorStatsSnapshot {
        val hits = streamCacheHits
        val misses = streamCacheMisses
        val total = hits + misses
        return MirrorStatsSnapshot(
            activeBaseUrl = activeBaseUrl,
            fastestMirrorEmaMs = mirrorLatencyTracker.fastestMirrorEmaMs(),
            streamCacheHitRate = if (total > 0) hits.toDouble() / total.toDouble() else null,
            mirrorLatenciesMs = mirrorLatencyTracker.mirrorLatencySnapshot(),
        )
    }

    private fun embedUrlForChannel(channelId: String, mirrorBase: String): String? {
        val stored = synchronized(healingLock) { channelEmbedUrls[channelId] }
        return when {
            !stored.isNullOrBlank() -> DlhdEmbedUrl.mirrorEmbedUrl(stored, mirrorBase)
            channelId.isNotBlank() -> DlhdEmbedUrl.embedUrlForMirror(mirrorBase, channelId)
            else -> null
        }
    }

    private fun isDaddyLiveMirror(baseUrl: String): Boolean {
        val host = URL(baseUrl.trimEnd('/')).host.lowercase()
        return GatewayConfig.DADDYLIVE_HOSTS.any { host.contains(it) }
    }

    fun noteStreamSuccess(channelId: String) {
        lastServedFromStaleCache = false
        if (breakerHalfOpen || isGlobalOutageActive()) {
            clearGlobalOutageIfOpen()
            breakerHalfOpen = false
            recordHealingAction("breaker_closed channel=$channelId")
        }
        synchronized(healingLock) {
            streamFailures.remove(channelId)
            invalidateCooldownUntilMs.remove(channelId)
        }
    }

    fun noteStreamFailure(channelId: String, exc: Exception) {
        val decision = StreamHealingPolicy.decide(exc)
        errorClassCounts.merge(decision.errorClass.name, 1L) { a, b -> a + b }
        recordHealingAction("classify ${decision.errorClass} channel=$channelId")

        // Busy / timeout / outage: count metrics + soft heal hooks, but never purge as if the
        // channel itself is broken (that stampedes cold Turnstile resolves).
        if (DaddyLiveErrorClassifier.isTransientError(exc) ||
            decision.errorClass == DaddyLiveErrorClass.OUTAGE ||
            decision.errorClass == DaddyLiveErrorClass.MIRROR_DEAD
        ) {
            refreshScope.launch {
                StreamHealingPolicy.apply(channelId, decision, healingHooks())
            }
            if (!DaddyLiveErrorClassifier.isChannelSpecificStreamFailure(exc)) {
                Log.d(TAG, "Skipping cache invalidate for ${decision.errorClass} channel=$channelId: ${exc.message}")
            }
            return
        }
        if (!DaddyLiveErrorClassifier.isChannelSpecificStreamFailure(exc)) {
            Log.d(TAG, "Skipping cache invalidate for global/mirror failure channel=$channelId: ${exc.message}")
            refreshScope.launch {
                StreamHealingPolicy.apply(channelId, decision, healingHooks())
            }
            return
        }
        val now = System.currentTimeMillis()
        val inCooldown = synchronized(healingLock) {
            now < (invalidateCooldownUntilMs[channelId] ?: 0L)
        }
        if (inCooldown) {
            Log.d(TAG, "Skipping invalidate during cooldown channel=$channelId")
            return
        }
        val count = synchronized(healingLock) {
            val next = (streamFailures[channelId] ?: 0) + 1
            streamFailures[channelId] = next
            next
        }
        Log.d(TAG, "Stream failure channel=$channelId class=${decision.errorClass} count=$count: ${exc.message}")
        refreshScope.launch {
            StreamHealingPolicy.apply(channelId, decision, healingHooks())
            if (count >= GatewayConfig.STREAM_FAILURE_INVALIDATE_THRESHOLD) {
                invalidateChannelCaches(channelId, exc)
                recordHealingAction("invalidate_channel $channelId failures=$count")
                synchronized(healingLock) {
                    invalidateCooldownUntilMs[channelId] = now + GatewayConfig.INVALIDATE_COOLDOWN_MS
                }
            }
        }
    }

    private fun healingHooks(): StreamHealingPolicy.Hooks = object : StreamHealingPolicy.Hooks {
        override fun noteBackoff(channelId: String, klass: DaddyLiveErrorClass) {
            // Semaphore wait + Retry-After headers already back off TiviMate; just log.
            Log.d(TAG, "backoff class=$klass channel=$channelId")
        }

        override suspend fun preferStale(channelId: String): Boolean {
            // Soft-serve happens inside resolve paths; flag helps /health + watchdog.
            val hasMemory = upstreamCache.containsKey(channelId)
            val hasDisk = staleGoodCacheStore.loadUpstream(
                channelId,
                GatewayConfig.STALE_DISK_TTL_MS,
            ) != null
            if (hasMemory || hasDisk) {
                lastServedFromStaleCache = true
            }
            return true
        }

        override suspend fun refreshTurnstile(channelId: String): Boolean {
            resportzParser.clearAuthCaches("token403:$channelId")
            recordHealingAction("refresh_turnstile channel=$channelId")
            return true
        }

        override suspend fun rotateMirror(channelId: String, klass: DaddyLiveErrorClass): Boolean {
            // Mirror cooldown already applied in fetch paths; nudge relay refresh on hard death.
            if (klass == DaddyLiveErrorClass.MIRROR_DEAD) {
                requestDomainRelayRefreshOnOutage()
            }
            return true
        }

        override suspend fun invalidateChannel(channelId: String): Boolean {
            invalidateChannelCaches(channelId)
            return true
        }

        override suspend fun refreshDomainRelay(): Boolean {
            requestDomainRelayRefreshOnOutage()
            return true
        }

        override suspend fun escalateOutage(klass: DaddyLiveErrorClass): Boolean {
            if (!isGlobalOutageActive()) {
                openGlobalOutage("classified_$klass")
            }
            return true
        }
    }

    fun recordHealingAction(action: String) {
        synchronized(healingLock) {
            recordHealingActionLocked(action)
        }
    }

    private fun recordHealingActionLocked(action: String) {
        val entry = "${System.currentTimeMillis()}:$action"
        lastHealingAction = action
        healingLog.addLast(entry)
        while (healingLog.size > GatewayConfig.HEALING_LOG_MAX) {
            healingLog.removeFirst()
        }
        Log.i(TAG, "Healing: $action")
    }

    fun healingSnapshot(): HealingSnapshot = synchronized(healingLock) {
        HealingSnapshot(
            lastAction = lastHealingAction,
            recentActions = healingLog.toList(),
            streamFailureCount = streamFailures.size,
            deadMirrorCount = deadMirrors.size,
            streamCacheSize = streamCache.size,
            upstreamCacheSize = upstreamCache.size,
            staleDiskEntries = staleGoodCacheStore.entryCount(),
            outageMode = isGlobalOutageActive(),
            cacheServeMode = lastServedFromStaleCache,
            breakerOpen = isGlobalOutageActive(),
            breakerState = breakerState(),
            breakerRemainingMs = outageRemainingMs(),
            outageOpenCount = consecutiveOutageOpens,
            lastUpstreamSuccessMs = lastUpstreamSuccessMs.takeIf { it > 0L },
            canary = lastCanarySnapshot,
            errorClasses = errorClassCounts.toMap(),
            lastMaintenanceMs = lastMaintenanceMs.takeIf { it > 0L },
            upstreamInFlight = upstreamFetchSem.inFlight,
            turnstileInFlight = RuntimeTuneRuntime.turnstileLimiter.inFlight,
        )
    }

    fun upstreamInFlight(): Int = upstreamFetchSem.inFlight

    fun turnstileInFlight(): Int = RuntimeTuneRuntime.turnstileLimiter.inFlight

    fun shouldDeferCanaryProbes(): Boolean =
        upstreamFetchSem.inFlight > 0 || RuntimeTuneRuntime.turnstileLimiter.inFlight > 0

    fun breakerState(): String = when {
        !isGlobalOutageActive() && !breakerHalfOpen -> "closed"
        breakerHalfOpen -> "half_open"
        else -> "open"
    }

    /**
     * Periodic maintenance: domain-relay refresh + runtime-tune pull + auth-cache hygiene.
     * Invoked by [com.thothassistant.stepdaddy.gateway.StreamHealthWatchdog].
     */
    suspend fun runMaintenanceTick(force: Boolean = false) {
        val now = System.currentTimeMillis()
        if (!force && lastMaintenanceMs > 0L &&
            now - lastMaintenanceMs < GatewayConfig.WATCHDOG_INTERVAL_MS
        ) {
            return
        }
        lastMaintenanceMs = now
        val app = appContext as? com.thothassistant.stepdaddy.gateway.GatewayApp
        if (app != null) {
            runCatching { app.domainRelayManager.refreshOnOutage() }
                .onSuccess { recordHealingAction("maintenance_domain_relay") }
            runCatching { app.runtimeTuneManager.refresh(reason = "watchdog") }
                .onSuccess { recordHealingAction("maintenance_runtime_tune") }
        }
        // Enter half-open near end of outage backoff so canaries can recover the breaker.
        if (isGlobalOutageActive() && outageRemainingMs() <= GatewayConfig.OUTAGE_BREAKER_BASE_MS) {
            breakerHalfOpen = true
            recordHealingAction("breaker_half_open remainingMs=${outageRemainingMs()}")
        }
        recordHealingAction("maintenance_tick")
    }

    suspend fun runCanaryProbes(apiUrl: String): CanarySnapshot {
        val now = System.currentTimeMillis()
        var goodOk = 0
        for (channelId in GatewayConfig.CANARY_GOOD_CHANNEL_IDS) {
            val ok = runCatching {
                withTimeout(GatewayConfig.OUTAGE_PROBE_TIMEOUT_MS) {
                    resolveStream(channelId, useProxy = true, apiUrl = apiUrl)
                }
            }.isSuccess
            if (ok) goodOk++
        }
        var badExpectedFail = 0
        for (channelId in GatewayConfig.CANARY_BAD_CHANNEL_IDS) {
            val failed = runCatching {
                withTimeout(GatewayConfig.OUTAGE_PROBE_TIMEOUT_MS) {
                    resolveStream(channelId, useProxy = true, apiUrl = apiUrl)
                }
            }.isFailure
            if (failed) badExpectedFail++
        }
        val snapshot = CanarySnapshot(
            goodOk = goodOk,
            goodTotal = GatewayConfig.CANARY_GOOD_CHANNEL_IDS.size,
            badExpectedFail = badExpectedFail,
            badTotal = GatewayConfig.CANARY_BAD_CHANNEL_IDS.size,
            lastProbeMs = now,
        )
        lastCanarySnapshot = snapshot
        recordHealingAction(
            "canary_probe good=$goodOk/${snapshot.goodTotal} bad_fail=$badExpectedFail/${snapshot.badTotal}",
        )
        if (goodOk > 0 && isGlobalOutageActive()) {
            clearGlobalOutageIfOpen()
        }
        return snapshot
    }

    suspend fun invalidateChannelCaches(channelId: String, reason: Exception? = null) {
        cacheMutex.withLock {
            invalidateChannelCachesLocked(channelId, reason)
        }
    }

    private fun invalidateChannelCachesLocked(channelId: String, reason: Exception? = null) {
        streamCache.keys.filter { it.startsWith("$channelId:") }.forEach { streamCache.remove(it) }
        if (DaddyLiveErrorClassifier.shouldPurgeUpstreamCache(reason)) {
            staleStreamCache.keys.filter { it.startsWith("$channelId:") }.forEach { staleStreamCache.remove(it) }
            upstreamCache.remove(channelId)
            resportzParser.clearWinningEmbed(channelId)
        } else {
            Log.d(TAG, "Keeping stale upstream cache for $channelId (${reason?.message})")
        }
        synchronized(healingLock) {
            streamFailures.remove(channelId)
        }
    }

    /** Drop expired fresh entries only; keep upstream entries within stale TTL for unrelated channels. */
    suspend fun invalidateStaleCaches() {
        cacheMutex.withLock {
            val now = System.currentTimeMillis()
            val staleTtl = if (isGlobalOutageActive()) {
                GatewayConfig.OUTAGE_STALE_GRACE_TTL_MS
            } else {
                GatewayConfig.STALE_STREAM_TTL_MS
            }
            val upstreamStaleTtl = if (isGlobalOutageActive()) {
                GatewayConfig.OUTAGE_STALE_GRACE_TTL_MS
            } else {
                GatewayConfig.UPSTREAM_STALE_TTL_MS
            }
            streamCache.entries.removeIf { now - it.value.savedAtMs > GatewayConfig.STREAM_CACHE_TTL_MS }
            staleStreamCache.entries.removeIf { now - it.value.savedAtMs > staleTtl }
            upstreamCache.entries.removeIf { now - it.value.savedAtMs > upstreamStaleTtl }
        }
        staleGoodCacheStore.purgeExpired(GatewayConfig.STALE_DISK_TTL_MS)
        recordHealingAction("purge_stale_caches")
    }

    /**
     * Content-proxy healing: drop rewritten playlists so the next `/tivimate-stream` hit
     * re-fetches m3u8. Keep upstream masterUrl bindings so refresh is a cheap CDN GET
     * (not a tiestep hub walk — that caused mid-play HTTP 429 stampedes in 3.0.55).
     */
    suspend fun invalidateFreshStreamCaches() {
        cacheMutex.withLock {
            streamCache.clear()
            // Force body re-fetch on next resolve while preserving boundAtMs / masterUrl.
            upstreamCache.replaceAll { _, entry ->
                entry.copy(savedAtMs = 0L)
            }
        }
        recordHealingAction("purge_fresh_stream_caches")
    }

    /** Drop all in-memory stream/upstream playlist caches (debug / live-heal). */
    suspend fun purgePlaylistCaches(reason: String = "debug_purge") {
        cacheMutex.withLock {
            streamCache.clear()
            upstreamCache.clear()
        }
        // Cold probes must also drop Turnstile page-ticket / playlist-token jars.
        resportzParser.clearAuthCaches(reason)
        resportzParser.clearAllWinningEmbeds()
        recordHealingAction("purge_playlist_caches $reason")
    }

    suspend fun probeMirrors(): Boolean {
        val probeTimeout = if (isGlobalOutageActive()) {
            GatewayConfig.OUTAGE_PROBE_TIMEOUT_MS
        } else {
            GatewayConfig.MIRROR_ATTEMPT_TIMEOUT_MS
        }
        if (isGlobalOutageActive()) {
            Log.i(TAG, "upstream-outage mode active; running fast mirror probe (${probeTimeout}ms)")
        }
        for (baseUrl in orderedMirrorUrls()) {
            if (isMirrorDead(baseUrl) || isMirrorCoolingDown(baseUrl)) continue
            try {
                val rows = withTimeout(probeTimeout) {
                    fetchChannelRows(baseUrl)
                }
                if (rows.isNotEmpty()) {
                    markMirrorAlive(baseUrl)
                    clearGlobalOutageIfOpen()
                    return true
                }
            } catch (exc: Exception) {
                markMirrorFailure(baseUrl)
                Log.d(TAG, "Mirror probe failed on $baseUrl: ${exc.message}")
            }
        }
        if (!isGlobalOutageActive()) {
            openGlobalOutage("mirror_probe_all_failed")
        }
        return false
    }

    private fun isMirrorDead(baseUrl: String): Boolean {
        val key = baseUrl.trimEnd('/')
        val failedAt = deadMirrors[key] ?: return false
        if (System.currentTimeMillis() - failedAt > GatewayConfig.DEAD_MIRROR_TTL_MS) {
            deadMirrors.remove(key)
            return false
        }
        return true
    }

    private fun markMirrorDead(baseUrl: String) {
        val key = baseUrl.trimEnd('/')
        deadMirrors[key] = System.currentTimeMillis()
        mirrorFailureCounts[key] = GatewayConfig.WATCHDOG_RESTART_THRESHOLD
        mirrorRetryAfterMs[key] = System.currentTimeMillis() + GatewayConfig.MIRROR_FAILURE_BACKOFF_MAX_MS
    }

    private fun markMirrorAlive(baseUrl: String) {
        val key = baseUrl.trimEnd('/')
        deadMirrors.remove(key)
        mirrorFailureCounts.remove(key)
        mirrorRetryAfterMs.remove(key)
    }

    private fun markMirrorFailure(baseUrl: String) {
        val key = baseUrl.trimEnd('/')
        val now = System.currentTimeMillis()
        val nextCount = (mirrorFailureCounts[key] ?: 0) + 1
        mirrorFailureCounts[key] = nextCount
        val backoff = min(
            GatewayConfig.MIRROR_FAILURE_BACKOFF_BASE_MS * (1L shl min(nextCount - 1, 4)),
            GatewayConfig.MIRROR_FAILURE_BACKOFF_MAX_MS,
        )
        mirrorRetryAfterMs[key] = now + backoff
        if (backoff >= GatewayConfig.DEAD_MIRROR_TTL_MS) {
            deadMirrors[key] = now
        }
        Log.i(TAG, "breaker-open mirror=$key backoffMs=$backoff failures=$nextCount")
    }

    private fun isMirrorCoolingDown(baseUrl: String): Boolean {
        val key = baseUrl.trimEnd('/')
        val retryAt = mirrorRetryAfterMs[key] ?: return false
        return System.currentTimeMillis() < retryAt
    }

    private fun openGlobalOutage(reason: String) {
        consecutiveOutageOpens++
        breakerHalfOpen = false
        val backoff = min(
            GatewayConfig.OUTAGE_BREAKER_BASE_MS * (1L shl min(consecutiveOutageOpens - 1, 4)),
            GatewayConfig.OUTAGE_BREAKER_MAX_MS,
        )
        outageModeUntilMs = System.currentTimeMillis() + backoff
        recordHealingAction("upstream_outage_open $reason backoffMs=$backoff opens=$consecutiveOutageOpens")
        requestDomainRelayRefreshOnOutage()
    }

    private fun requestDomainRelayRefreshOnOutage() {
        val app = appContext as? com.thothassistant.stepdaddy.gateway.GatewayApp ?: return
        refreshScope.launch {
            runCatching { app.domainRelayManager.refreshOnOutage() }
        }
    }

    private fun clearGlobalOutageIfOpen() {
        if (outageModeUntilMs == 0L && !breakerHalfOpen) return
        outageModeUntilMs = 0L
        consecutiveOutageOpens = 0
        breakerHalfOpen = false
        recordHealingAction("upstream_outage_closed")
    }

    fun isGlobalOutageActive(): Boolean = System.currentTimeMillis() < outageModeUntilMs

    /** True when mirrors look unhealthy enough to prefer stale-good over a long resolve. */
    private fun likelyUpstreamDegraded(): Boolean {
        if (consecutiveOutageOpens > 0) return true
        if (deadMirrors.isNotEmpty()) return true
        if (lastUpstreamSuccessMs <= 0L && mirrorFailureCounts.isNotEmpty()) return true
        return false
    }

    fun outageRemainingMs(): Long = (outageModeUntilMs - System.currentTimeMillis()).coerceAtLeast(0L)

    fun shouldSuppressRestartForOutage(): Boolean = isGlobalOutageActive() || lastServedFromStaleCache

    fun reportHealthyStart() {
        lastServedFromStaleCache = false
        clearGlobalOutageIfOpen()
    }

    fun wasLastServeFromStaleCache(): Boolean = lastServedFromStaleCache

    private fun loadDiskCache() {
        val raw = prefs.getString("channels_json", null) ?: return
        try {
            val root = JSONObject(raw)
            val rows = root.getJSONArray("channels")
            val parsed = buildList {
                for (index in 0 until rows.length()) {
                    val row = rows.getJSONObject(index)
                    val id = row.optString("id")
                    val name = row.optString("name")
                    val tvgId = row.optString("tvg_id").takeIf { it.isNotBlank() }
                        ?: epgChannelMapper?.tvgIdFor(id, name)
                    val cachedLogo = row.optString("logo").takeIf { it.isNotBlank() }
                    val cachedEmbedUrl = row.optString("embed_url").takeIf { it.isNotBlank() }
                    if (id.isNotBlank() && name.isNotBlank()) {
                        cachedEmbedUrl?.let { url ->
                            synchronized(healingLock) {
                                channelEmbedUrls[id] = url
                            }
                        }
                        add(channelFromRow(id, name, tvgId, cachedLogo, cachedEmbedUrl, fastPath = true))
                    }
                }
            }
            if (parsed.isNotEmpty()) {
                channels = parsed
                channelRevision++
            }
            activeBaseUrl = root.optString("base_url", environment.effectiveDlhdBaseUrl())
            lastChannelRefreshMs = root.optLong("saved_at", 0L)
        } catch (_: Exception) {
            // Ignore corrupt cache.
        }
    }

    private fun channelFromRow(
        channelId: String,
        channelName: String,
        cachedTvgId: String? = null,
        cachedLogo: String? = null,
        cachedEmbedUrl: String? = null,
        fastPath: Boolean = false,
    ): Channel {
        val id = channelId.trim()
        val upstreamName = channelName.trim().replace("#", "")
        val name = channelNameOverrides.nameFor(id, upstreamName)
        val tags = channelMetaStore?.tagsFor(upstreamName).orEmpty()
            .ifEmpty { channelMetaStore?.tagsFor(name).orEmpty() }
        val mappedId = epgChannelMapper?.tvgIdFor(id, upstreamName)
            ?: epgChannelMapper?.tvgIdFor(id, name)
        val tvgId = mappedId?.takeIf { it.isNotBlank() }
            ?: cachedTvgId?.takeIf { it.isNotBlank() }
            ?: if (fastPath) null else tvgIdResolver?.resolve(name, groupTitle = tags.firstOrNull())?.tvgId
        val logo = cachedLogo?.takeIf { logoResolver?.isPersistedRemoteLogo(it) == true }
        return Channel(
            id = id,
            name = name,
            tags = tags,
            tvgId = tvgId,
            logo = logo,
            embedUrl = cachedEmbedUrl?.takeIf { it.isNotBlank() },
        )
    }

    private fun saveDiskCache() {
        if (channels.isEmpty()) return
        val channelsArray = org.json.JSONArray()
        channels.forEach { channel ->
            val row = JSONObject()
                .put("id", channel.id)
                .put("name", channel.name)
                .put("tvg_id", channel.tvgId)
            channel.embedUrl?.takeIf { it.isNotBlank() }?.let { row.put("embed_url", it) }
            channel.logo?.takeIf { it.isNotBlank() }?.let { row.put("logo", it) }
            channelsArray.put(row)
        }
        val payload = JSONObject()
            .put("saved_at", System.currentTimeMillis())
            .put("base_url", activeBaseUrl)
            .put("channels", channelsArray)
        prefs.edit().putString("channels_json", payload.toString()).apply()
    }

    companion object {
        private const val TAG = "DaddyLiveClient"
    }

    private fun embedReferer(host: String): String? {
        val trimmed = host.trim()
        if (trimmed.isEmpty()) return null
        return if (trimmed.startsWith("http://") || trimmed.startsWith("https://")) {
            trimmed.trimEnd('/') + "/"
        } else {
            "https://${trimmed.trimEnd('/')}/"
        }
    }
}
