package com.thothassistant.stepdaddy.gateway.upstream

import android.content.Context
import android.util.Log
import com.thothassistant.stepdaddy.gateway.FireMemoryGuard
import com.thothassistant.stepdaddy.gateway.GatewayEnvironment
import com.thothassistant.stepdaddy.gateway.diagnostics.RuntimeTuneRuntime
import com.thothassistant.stepdaddy.gateway.epg.EpgChannelMapper
import com.thothassistant.stepdaddy.gateway.epg.TvgIdResolver
import com.thothassistant.stepdaddy.gateway.model.Channel
import com.thothassistant.stepdaddy.gateway.model.UpstreamManifest
import com.thothassistant.stepdaddy.gateway.turnstile.HeadlessTurnstileTicketProvider
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import okhttp3.OkHttpClient
import java.net.URL
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean

class DaddyLiveClient(
    private val environment: GatewayEnvironment,
    private val epgChannelMapper: EpgChannelMapper? = null,
    tvgIdResolver: TvgIdResolver? = null,
    private val logoResolver: LogoResolver? = null,
    private val channelMetaStore: ChannelMetaStore? = null,
    resportzParser: ResportzParser? = null,
    private val client: OkHttpClient = ResportzParser.defaultClient(),
    context: Context,
) {
    private val appContext = context.applicationContext
    private val fireLite = FireMemoryGuard.deferHeavyBootWork(appContext)
    private val staleGoodCacheStore = StaleGoodCacheStore(context)
    private val catalogStore = DaddyLiveCatalogStore(
        context,
        client,
        epgChannelMapper,
        tvgIdResolver,
        logoResolver,
        channelMetaStore,
    )
    private val mirrorLatencyTracker = MirrorLatencyTracker()
    /** Per in-flight hub acquire: set true when Turnstile path released the slot early. */
    private val hubSlotReleaseFlags = ArrayDeque<AtomicBoolean>()
    private val hubSlotReleaseLock = Any()

    private val resportzParser: ResportzParser =
        resportzParser ?: ResportzParser(
            mirrorLatencyTracker = mirrorLatencyTracker,
            // Hidden in-process WebView on an app-private virtual display — never a draw-over
            // window and never the top-level dembed page ("only works when embedded").
            turnstileTicketProvider = buildTurnstileProvider(appContext, client),
            beforeTurnstileObtain = { releaseUpstreamSlotForTurnstile() },
        )
    private val refreshScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val loadMutex = Mutex()
    private val cacheMutex = Mutex()
    private val healingLock = Any()
    private val upstreamFetchSem = RuntimeTuneRuntime.upstreamFetchLimiter
    private val zapPrewarm = StreamZapPrewarm(
        scope = refreshScope,
        resolve = { channelId ->
            resolveStream(channelId, useProxy = true, apiUrl = environment.loopbackBase(), background = true)
        },
    )
    private val bootWarmup = BootStreamWarmup(
        scope = refreshScope,
        resolve = { channelId ->
            resolveStream(channelId, useProxy = true, apiUrl = environment.loopbackBase(), background = true)
        },
        isUpstreamBusy = {
            upstreamFetchSem.inFlight > 0 ||
                RuntimeTuneRuntime.turnstileLimiter.inFlight > 0 ||
                outageBreaker.isLockedOut()
        },
        log = { Log.i(TAG, it) },
    )
    @Volatile
    private var refreshInFlight = false
    private val streamCache = mutableMapOf<String, CachedManifest>()
    private val staleStreamCache = mutableMapOf<String, CachedManifest>()
    private val upstreamCache = mutableMapOf<String, CachedUpstream>()
    /** Singleflight keys for background playlist soft-refresh. */
    private val streamRefreshInFlight = ConcurrentHashMap<String, Boolean>()
    private val mirrorHealth = MirrorHealthRegistry()
    private val outageBreaker = GlobalOutageBreaker()
    private val channelMirrorCooldowns = ChannelMirrorCooldowns()
    private val turnstileCooldowns = TurnstileChannelCooldowns()
    private val streamFailures = mutableMapOf<String, Int>()
    private val invalidateCooldownUntilMs = mutableMapOf<String, Long>()
    private val healingLog = ArrayDeque<String>(GatewayConfig.HEALING_LOG_MAX)
    @Volatile
    private var lastHealingAction: String = "none"
    @Volatile
    private var lastServedFromStaleCache: Boolean = false
    @Volatile
    private var lastUpstreamSuccessMs: Long = 0L
    @Volatile
    private var streamCacheHits: Long = 0L
    @Volatile
    private var streamCacheMisses: Long = 0L
    private val errorClassCounts = ConcurrentHashMap<String, Long>()

    @Volatile
    var channels: List<Channel> = emptyList()
        private set

    /** Fast membership set for unknown-id rejection (rebuilt with [channels]). */
    @Volatile
    private var channelIdSet: Set<String> = emptySet()

    @Volatile
    private var channelRevision: Int = 0

    @Volatile
    var activeBaseUrl: String = environment.effectiveDlhdBaseUrl()
        private set

    private var lastChannelRefreshMs: Long = 0L
    private val initialLoadGate = CompletableDeferred<Unit>()

    private val mirrorFetcher = MirrorManifestFetcher(
        scope = refreshScope,
        mirrorHealth = mirrorHealth,
        channelMirrorCooldowns = channelMirrorCooldowns,
        turnstileCooldowns = turnstileCooldowns,
        fetchFromMirror = { channelId, baseUrl ->
            if (!isDaddyLiveMirror(baseUrl)) error("Non-DaddyLive mirrors not implemented in MVP: $baseUrl")
            this.resportzParser.fetchManifest(channelId, baseUrl, embedUrlForChannel(channelId, baseUrl))
        },
        onMirrorSuccess = { channelId, baseUrl, manifest, latencyMs -> onMirrorSuccess(channelId, baseUrl, manifest, latencyMs) },
        onMirrorFailure = { baseUrl -> mirrorLatencyTracker.recordMirrorFailure(baseUrl) },
        mirrorAttemptTimeoutMs = { mirrorAttemptTimeoutMs() },
        streamFetchTimeoutMs = { streamFetchTimeoutMs() },
        log = { Log.i(TAG, it) },
    )

    private val upstreamMonitor = DaddyLiveUpstreamMonitor(
        appContext = appContext,
        scope = refreshScope,
        mirrorHealth = mirrorHealth,
        outageBreaker = outageBreaker,
        candidateMirrors = { candidateMirrorUrls() },
        fetchMirrorRows = { baseUrl -> catalogStore.fetchRows(baseUrl, isDaddyLiveMirror(baseUrl)) },
        resolveCanary = { channelId ->
            resolveStream(channelId, useProxy = true, apiUrl = environment.loopbackBase(), background = true)
        },
        recordHealingAction = { recordHealingAction(it) },
    )

    fun channelRevision(): Int = channelRevision

    /** Unknown/malformed ids are rejected (404) before any mirror or hub fetch. */
    fun acceptsChannelId(channelId: String, allowUnlisted: Boolean = false): Boolean =
        ChannelIdValidator.isAcceptable(channelId, channelIdSet, allowUnlisted)

    private fun publishChannels(next: List<Channel>) {
        channels = next
        channelIdSet = next.mapTo(HashSet(next.size)) { it.id }
        channelRevision++
    }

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
            publishChannels(next)
            catalogStore.saveDisk(channels, activeBaseUrl)
            Log.i(TAG, "EPG overrides applied to $updated DaddyLive channels")
        }
        return updated
    }

    suspend fun awaitInitialLoad() {
        initialLoadGate.await()
    }

    init {
        // Fast path: serve disk-cached channels before HTTP listen (async load blocked boot for seconds).
        catalogStore.loadDisk()?.let { disk ->
            if (disk.channels.isNotEmpty()) publishChannels(disk.channels)
            activeBaseUrl = disk.baseUrl ?: environment.effectiveDlhdBaseUrl()
            lastChannelRefreshMs = disk.savedAtMs
        }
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
                publishChannels(enriched)
                catalogStore.saveDisk(channels, activeBaseUrl)
            }
            return result
        }
    }

    private fun enrichCachedChannelsQuietly() {
        val enricher = catalogLogoEnricher() ?: return
        val (enriched, result) = enricher.enrichChannels(channels)
        if (result.assigned > 0) {
            publishChannels(enriched)
            catalogStore.saveDisk(channels, activeBaseUrl)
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

    /**
     * Serial boot warmup: recently-good channels first, then the lite prewarm list, one at a
     * time with backoff — never a parallel fan-out across mirrors, never during playback.
     */
    fun schedulePrewarm() {
        val prewarm = if (fireLite) GatewayConfig.PREWARM_CHANNEL_IDS_LITE else GatewayConfig.PREWARM_CHANNEL_IDS
        val recent = staleGoodCacheStore.recentChannelIds(GatewayConfig.BOOT_WARMUP_MAX_CHANNELS)
        val known = channelIdSet
        val ids = (recent + prewarm).distinct().filter { ChannelIdValidator.isAcceptable(it, known) }
        bootWarmup.start(ids)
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
                publishChannels(if (enricher != null) enricher.enrichChannels(loaded).first else loaded)
                lastChannelRefreshMs = System.currentTimeMillis()
                catalogStore.saveDisk(channels, activeBaseUrl)
            }
        }
    }

    /**
     * @param allowUnlisted event `tv|<id>` mirrors may reference ids outside the 24/7 list.
     * @param background warmup/prewarm resolve — skips neighbor zap-prewarm fan-out.
     * @throws ChannelNotFoundException before any mirror/hub fetch for unknown ids.
     */
    suspend fun resolveStream(
        channelId: String,
        useProxy: Boolean = false,
        apiUrl: String = "",
        allowUnlisted: Boolean = false,
        background: Boolean = false,
    ): String {
        ChannelIdValidator.requireAcceptable(channelId, channelIdSet, allowUnlisted)
        val now = System.currentTimeMillis()
        val cacheKey = "$channelId:${if (useProxy) 1 else 0}:$apiUrl"
        cacheMutex.withLock {
            val cached = streamCache[cacheKey]
            if (cached != null) {
                val ttl = HlsPlaylistKind.cacheTtlMs(cached.rewrittenPlaylist, GatewayConfig.STREAM_CACHE_TTL_MS)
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
        if (isGlobalOutageActive() || likelyUpstreamDegraded() || turnstileCooldowns.isCoolingDown(channelId)) {
            serveStaleStreamFromCaches(cacheKey, channelId, now)?.let { return it }
        }
        if (background && UserStreamActivity.isActive()) throw BackgroundResolveDeferredException(channelId)
        try {
            return if (background) {
                withContext(BackgroundResolve) { resolveStreamSync(channelId, useProxy, apiUrl, cacheKey, true) }
            } else {
                resolveStreamSync(channelId, useProxy, apiUrl, cacheKey, false)
            }
        } catch (exc: TimeoutCancellationException) {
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
        background: Boolean = false,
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
        if (!background && useProxy && apiUrl.isNotBlank()) {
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
                resolveStreamSync(channelId, useProxy, apiUrl, cacheKey, background = true)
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
                val ttl = HlsPlaylistKind.cacheTtlMs(cached.manifest.playlistText, GatewayConfig.UPSTREAM_CACHE_TTL_MS)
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
                // A live CDN playlist is proof upstream works — close any lockout for everyone.
                closeBreakerOnSuccess("master_refresh $channelId")
                return refreshed
            }
            // Master URL died (403/404/token) — drop body+bind so full resolve can replace it.
            cacheMutex.withLock {
                upstreamCache.remove(channelId)
            }
            resportzParser.clearWinningEmbed(channelId)
            recordHealingAction("master_refresh_miss $channelId")
        }
        // Turnstile cooldown is per channel: other channels keep resolving normally.
        val turnstileLeft = turnstileCooldowns.remainingMs(channelId)
        if (turnstileLeft > 0L) {
            serveStaleUpstreamFromCaches(channelId, now)?.let { return it }
            throw TurnstileHandshakeException("turnstile_cooldown remainingMs=$turnstileLeft")
        }
        val admission = outageBreaker.admit()
        if (admission == GlobalOutageBreaker.Admission.BLOCKED) {
            serveStaleUpstreamFromCaches(channelId, now)?.let { return it }
            throw IllegalStateException("upstream_outage")
        }
        // Soft-serve / fail-fast when hub slots or Turnstile WebView are already busy —
        // do not queue behind a long handshake.
        val turnstileBusy = RuntimeTuneRuntime.turnstileLimiter.inFlight > 0
        if (upstreamFetchSem.inFlight >= GatewayConfig.UPSTREAM_FETCH_MAX_CONCURRENT || turnstileBusy) {
            serveStaleUpstreamFromCaches(channelId, now)?.let {
                if (admission == GlobalOutageBreaker.Admission.PROBE) outageBreaker.releaseProbe()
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
            if (admission == GlobalOutageBreaker.Admission.PROBE) outageBreaker.releaseProbe()
            serveStaleUpstreamFromCaches(channelId, now)?.let {
                recordHealingAction("soft_serve_upstream_busy $channelId")
                return it
            }
            throw IllegalStateException("upstream_busy")
        }
        val releasedEarly = AtomicBoolean(false)
        synchronized(hubSlotReleaseLock) { hubSlotReleaseFlags.addLast(releasedEarly) }
        try {
            val manifest = fetchManifestWithMirrorsInner(channelId, now)
            if (admission == GlobalOutageBreaker.Admission.PROBE) {
                closeBreakerOnSuccess("half_open_probe_ok $channelId")
            }
            return manifest
        } catch (exc: MirrorsUnreachableException) {
            if (admission == GlobalOutageBreaker.Admission.PROBE) {
                val backoff = outageBreaker.recordProbeFailure()
                recordHealingAction("half_open_probe_fail $channelId backoffMs=$backoff")
            } else {
                // Every mirror's watch page/hub failed for this request — confirm via mirror API.
                requestMirrorProbe("all_mirrors_unreachable $channelId")
            }
            serveStaleUpstreamFromCaches(channelId, System.currentTimeMillis())?.let { return it }
            throw exc
        } catch (exc: Exception) {
            // Turnstile / channel-specific / busy: no verdict about mirrors — no strike.
            if (admission == GlobalOutageBreaker.Admission.PROBE) outageBreaker.releaseProbe()
            if (exc is TurnstileHandshakeException) {
                serveStaleUpstreamFromCaches(channelId, System.currentTimeMillis())?.let { return it }
                // Uniform 504 class for the channel; the reason stays in the message.
                throw TurnstileHandshakeException("turnstile_cooldown reason=${exc.message}")
            }
            throw exc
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

    private suspend fun fetchManifestWithMirrorsInner(channelId: String, startedAtMs: Long): UpstreamManifest {
        val mirrors = candidateMirrorUrls()
        if (GatewayConfig.HEDGED_MIRROR_RACE_ENABLED && !isGlobalOutageActive() && mirrors.size >= 2) {
            val elapsed = System.currentTimeMillis() - startedAtMs
            val budget = minOf(
                GatewayConfig.HEDGED_MIRROR_RACE_TIMEOUT_MS,
                streamFetchTimeoutMs() - elapsed,
                mirrorAttemptTimeoutMs(),
            )
            mirrorFetcher.tryHedgedRace(channelId, mirrors, budget)?.let { return it }
        }
        return mirrorFetcher.fetchSerial(channelId, mirrors, startedAtMs)
    }

    private suspend fun onMirrorSuccess(
        channelId: String,
        baseUrl: String,
        manifest: UpstreamManifest,
        latencyMs: Long,
    ) {
        mirrorLatencyTracker.recordMirrorSuccess(baseUrl, latencyMs)
        mirrorHealth.markAlive(baseUrl)
        channelMirrorCooldowns.clear(channelId, baseUrl)
        turnstileCooldowns.clear(channelId)
        activeBaseUrl = baseUrl
        closeBreakerOnSuccess("stream_ok $channelId")
        val savedAt = System.currentTimeMillis()
        cacheMutex.withLock {
            upstreamCache[channelId] = CachedUpstream(savedAt, manifest)
        }
        staleGoodCacheStore.saveUpstream(channelId, manifest)
        lastUpstreamSuccessMs = savedAt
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
                staleStreamCache[cacheKey] = CachedManifest(disk.savedAtMs, disk.playlist)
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
        if (isGlobalOutageActive()) GatewayConfig.OUTAGE_STALE_GRACE_TTL_MS else GatewayConfig.STALE_STREAM_TTL_MS

    private fun upstreamStaleTtlMs(): Long =
        if (isGlobalOutageActive()) GatewayConfig.OUTAGE_STALE_GRACE_TTL_MS else GatewayConfig.UPSTREAM_STALE_TTL_MS

    private fun mirrorAttemptTimeoutMs(): Long =
        if (isGlobalOutageActive()) {
            GatewayConfig.OUTAGE_MIRROR_ATTEMPT_TIMEOUT_MS
        } else {
            GatewayConfig.MIRROR_ATTEMPT_TIMEOUT_MS
        }

    private suspend fun loadChannelsFromUpstream(): List<Channel> {
        var lastError: Exception? = null
        for (baseUrl in orderedMirrorUrls()) {
            if (mirrorHealth.isDead(baseUrl)) continue
            try {
                val loaded = catalogStore.fetchChannels(baseUrl, isDaddyLiveMirror(baseUrl))
                if (loaded.isEmpty()) continue
                mirrorHealth.markAlive(baseUrl)
                activeBaseUrl = baseUrl
                return loaded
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

    /** Healthy-first mirror order (dead/cooling excluded). */
    private fun orderedMirrorUrls(): List<String> =
        MirrorLatencyTracker.orderedMirrorUrls(
            activeBaseUrl = activeBaseUrl,
            dlhdBaseUrl = environment.effectiveDlhdBaseUrl(),
            configuredMirrors = environment.effectiveMirrorUrls(),
            mirrorLatencyMs = mirrorLatencyTracker::mirrorLatencyMs,
            isExcluded = { baseUrl ->
                isMirrorBlocked(baseUrl) || mirrorHealth.isDead(baseUrl) || mirrorHealth.isCoolingDown(baseUrl)
            },
        )

    /** Every non-blocked mirror; the fetcher applies health filters and half-open fallback. */
    private fun candidateMirrorUrls(): List<String> =
        MirrorLatencyTracker.orderedMirrorUrls(
            activeBaseUrl = activeBaseUrl,
            dlhdBaseUrl = environment.effectiveDlhdBaseUrl(),
            configuredMirrors = environment.effectiveMirrorUrls(),
            mirrorLatencyMs = mirrorLatencyTracker::mirrorLatencyMs,
            isExcluded = { baseUrl -> isMirrorBlocked(baseUrl) },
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
        val stored = catalogStore.embedUrlFor(channelId)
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
        closeBreakerOnSuccess("stream_served $channelId")
        synchronized(healingLock) {
            streamFailures.remove(channelId)
            invalidateCooldownUntilMs.remove(channelId)
        }
    }

    fun noteStreamFailure(channelId: String, exc: Exception) {
        if (exc is ChannelNotFoundException) return
        val decision = StreamHealingPolicy.decide(exc)
        errorClassCounts.merge(decision.errorClass.name, 1L) { a, b -> a + b }
        recordHealingAction("classify ${decision.errorClass} channel=$channelId")

        // Busy / timeout / outage: count metrics + soft heal hooks, but never purge as if the
        // channel itself is broken (that stampedes cold Turnstile resolves).
        if (DaddyLiveErrorClassifier.isTransientError(exc) ||
            decision.errorClass == DaddyLiveErrorClass.OUTAGE ||
            decision.errorClass == DaddyLiveErrorClass.MIRROR_DEAD
        ) {
            refreshScope.launch { StreamHealingPolicy.apply(channelId, decision, healingHooks) }
            return
        }
        if (!DaddyLiveErrorClassifier.isChannelSpecificStreamFailure(exc)) {
            Log.d(TAG, "Skipping cache invalidate for global/mirror failure channel=$channelId: ${exc.message}")
            refreshScope.launch { StreamHealingPolicy.apply(channelId, decision, healingHooks) }
            return
        }
        val now = System.currentTimeMillis()
        val inCooldown = synchronized(healingLock) { now < (invalidateCooldownUntilMs[channelId] ?: 0L) }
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
            StreamHealingPolicy.apply(channelId, decision, healingHooks)
            if (count >= GatewayConfig.STREAM_FAILURE_INVALIDATE_THRESHOLD) {
                invalidateChannelCaches(channelId, exc)
                recordHealingAction("invalidate_channel $channelId failures=$count")
                synchronized(healingLock) {
                    invalidateCooldownUntilMs[channelId] = now + GatewayConfig.INVALIDATE_COOLDOWN_MS
                }
            }
        }
    }

    private val healingHooks: StreamHealingPolicy.Hooks = DaddyLiveHealingHooks(
        hasStaleFor = { id ->
            upstreamCache.containsKey(id) ||
                staleGoodCacheStore.loadUpstream(id, GatewayConfig.STALE_DISK_TTL_MS) != null
        },
        markServedStale = { lastServedFromStaleCache = true },
        clearAuthCaches = { reason -> this.resportzParser.clearAuthCaches(reason) },
        invalidateChannel = { id -> invalidateChannelCaches(id) },
        requestDomainRelayRefresh = { requestDomainRelayRefresh() },
        requestMirrorProbe = { reason -> requestMirrorProbe(reason) },
        recordHealingAction = { recordHealingAction(it) },
    )

    fun recordHealingAction(action: String) {
        synchronized(healingLock) {
            val entry = "${System.currentTimeMillis()}:$action"
            lastHealingAction = action
            healingLog.addLast(entry)
            while (healingLog.size > GatewayConfig.HEALING_LOG_MAX) {
                healingLog.removeFirst()
            }
        }
        Log.i(TAG, "Healing: $action")
    }

    fun healingSnapshot(): HealingSnapshot = synchronized(healingLock) {
        HealingSnapshot(
            lastAction = lastHealingAction,
            recentActions = healingLog.toList(),
            streamFailureCount = streamFailures.size,
            deadMirrorCount = mirrorHealth.deadCount(),
            streamCacheSize = streamCache.size,
            upstreamCacheSize = upstreamCache.size,
            staleDiskEntries = staleGoodCacheStore.entryCount(),
            outageMode = isGlobalOutageActive(),
            cacheServeMode = lastServedFromStaleCache,
            breakerOpen = isGlobalOutageActive(),
            breakerState = breakerState(),
            breakerRemainingMs = outageRemainingMs(),
            outageOpenCount = outageBreaker.openCount(),
            lastUpstreamSuccessMs = lastUpstreamSuccessMs.takeIf { it > 0L },
            canary = upstreamMonitor.lastCanarySnapshot,
            errorClasses = errorClassCounts.toMap(),
            lastMaintenanceMs = upstreamMonitor.lastMaintenanceMs.takeIf { it > 0L },
            upstreamInFlight = upstreamFetchSem.inFlight,
            turnstileInFlight = RuntimeTuneRuntime.turnstileLimiter.inFlight,
            turnstileCooldownChannels = turnstileCooldowns.activeCount(),
            bootWarmup = bootWarmup.lastSummary,
        )
    }

    fun upstreamInFlight(): Int = upstreamFetchSem.inFlight

    fun turnstileInFlight(): Int = RuntimeTuneRuntime.turnstileLimiter.inFlight

    fun shouldDeferCanaryProbes(): Boolean =
        upstreamFetchSem.inFlight > 0 || RuntimeTuneRuntime.turnstileLimiter.inFlight > 0

    fun breakerState(): String = outageBreaker.stateLabel()

    /** Periodic maintenance (watchdog cadence): domain-relay + runtime-tune pull. */
    suspend fun runMaintenanceTick(force: Boolean = false) = upstreamMonitor.runMaintenanceTick(force)

    suspend fun runCanaryProbes(apiUrl: String): CanarySnapshot = upstreamMonitor.runCanaryProbes()

    suspend fun invalidateChannelCaches(channelId: String, reason: Exception? = null) {
        cacheMutex.withLock {
            streamCache.keys.filter { it.startsWith("$channelId:") }.forEach { streamCache.remove(it) }
            if (DaddyLiveErrorClassifier.shouldPurgeUpstreamCache(reason)) {
                staleStreamCache.keys.filter { it.startsWith("$channelId:") }.forEach { staleStreamCache.remove(it) }
                upstreamCache.remove(channelId)
                resportzParser.clearWinningEmbed(channelId)
            } else {
                Log.d(TAG, "Keeping stale upstream cache for $channelId (${reason?.message})")
            }
        }
        synchronized(healingLock) {
            streamFailures.remove(channelId)
        }
    }

    /** Drop expired fresh entries only; keep upstream entries within stale TTL for unrelated channels. */
    suspend fun invalidateStaleCaches() {
        cacheMutex.withLock {
            val now = System.currentTimeMillis()
            val staleTtl = staleStreamTtlMs()
            val upstreamStaleTtl = upstreamStaleTtlMs()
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
            upstreamCache.replaceAll { _, entry -> entry.copy(savedAtMs = 0L) }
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

    /** Mirror API probe — the only path that may arm the global lockout. */
    suspend fun probeMirrors(): Boolean = upstreamMonitor.probeMirrors()

    private fun requestMirrorProbe(reason: String) = upstreamMonitor.requestMirrorProbe(reason)

    private fun requestDomainRelayRefresh() = upstreamMonitor.requestDomainRelayRefresh()

    private fun closeBreakerOnSuccess(reason: String) = upstreamMonitor.closeOnSuccess(reason)

    fun isGlobalOutageActive(): Boolean = outageBreaker.isLockedOut()

    /** True when mirrors look unhealthy enough to prefer stale-good over a long resolve. */
    private fun likelyUpstreamDegraded(): Boolean {
        if (outageBreaker.state() != GlobalOutageBreaker.State.CLOSED) return true
        if (mirrorHealth.deadCount() > 0) return true
        if (lastUpstreamSuccessMs <= 0L && mirrorHealth.hasFailures()) return true
        return false
    }

    fun outageRemainingMs(): Long = outageBreaker.remainingMs()

    fun shouldSuppressRestartForOutage(): Boolean = isGlobalOutageActive() || lastServedFromStaleCache

    fun reportHealthyStart() {
        lastServedFromStaleCache = false
    }

    fun wasLastServeFromStaleCache(): Boolean = lastServedFromStaleCache

    private fun embedReferer(host: String): String? {
        val trimmed = host.trim()
        if (trimmed.isEmpty()) return null
        return if (trimmed.startsWith("http://") || trimmed.startsWith("https://")) {
            trimmed.trimEnd('/') + "/"
        } else {
            "https://${trimmed.trimEnd('/')}/"
        }
    }

    companion object {
        private const val TAG = "DaddyLiveClient"

        private fun buildTurnstileProvider(context: Context, client: OkHttpClient): TurnstileTicketProvider {
            if (!GatewayConfig.HEADLESS_TURNSTILE_ENABLED || !HeadlessTurnstileTicketProvider.isSupported(context)) {
                Log.w(TAG, "Headless Turnstile unavailable; using UnavailableTurnstileTicketProvider")
                return UnavailableTurnstileTicketProvider
            }
            return HeadlessTurnstileTicketProvider(context, HttpPageTicketClient(client))
        }
    }
}
