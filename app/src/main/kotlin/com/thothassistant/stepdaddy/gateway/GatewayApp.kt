package com.thothassistant.stepdaddy.gateway

import android.app.Application
import android.util.Log
import com.thothassistant.stepdaddy.gateway.epg.EpgChannelMapper
import com.thothassistant.stepdaddy.gateway.epg.EpgManager
import com.thothassistant.stepdaddy.gateway.epg.EpgShareIdBridge
import com.thothassistant.stepdaddy.gateway.epg.EpgStore
import com.thothassistant.stepdaddy.gateway.epg.TvtvUsEpgFetcher
import com.thothassistant.stepdaddy.gateway.epg.Us2PremiumEpgCatalog
import com.thothassistant.stepdaddy.gateway.epg.IptvOrgNameIndex
import com.thothassistant.stepdaddy.gateway.epg.TvgIdResolver
import com.thothassistant.stepdaddy.gateway.upstream.CategoryOverrideStore
import com.thothassistant.stepdaddy.gateway.upstream.ChannelMetaStore
import com.thothassistant.stepdaddy.gateway.upstream.LogoResolver
import com.thothassistant.stepdaddy.gateway.upstream.PlaylistCache
import com.thothassistant.stepdaddy.gateway.upstream.SupplementSource
import com.thothassistant.stepdaddy.gateway.upstream.EventStreamHealthMonitor
import java.util.concurrent.Executors
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

class GatewayApp : Application() {
    private val appScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val componentsReady = CompletableDeferred<Unit>()
    private val initMutex = Mutex()
    private val bootKickExecutor = Executors.newSingleThreadExecutor()

    lateinit var gatewayEnvironment: GatewayEnvironment
        private set

    private var _playlistCache: PlaylistCache? = null
    private var _epgChannelMapper: EpgChannelMapper? = null
    private var _iptvOrgNameIndex: IptvOrgNameIndex? = null
    private var _tvgIdResolver: TvgIdResolver? = null
    private var _epgShareIdBridge: EpgShareIdBridge? = null
    private var _channelMetaStore: ChannelMetaStore? = null
    private var _logoResolver: LogoResolver? = null
    private var _supplementSource: SupplementSource? = null
    private var _epgManager: EpgManager? = null

    val playlistCache: PlaylistCache
        get() = _playlistCache ?: error("Gateway components not initialized")

    val epgChannelMapper: EpgChannelMapper
        get() = _epgChannelMapper ?: error("Gateway components not initialized")

    val tvgIdResolver: TvgIdResolver
        get() = _tvgIdResolver ?: error("Gateway components not initialized")

    val epgShareIdBridge: EpgShareIdBridge
        get() = _epgShareIdBridge ?: error("Gateway components not initialized")

    val channelMetaStore: ChannelMetaStore
        get() = _channelMetaStore ?: error("Gateway components not initialized")

    val logoResolver: LogoResolver
        get() = _logoResolver ?: error("Gateway components not initialized")

    val supplementSource: SupplementSource
        get() = _supplementSource ?: error("Gateway components not initialized")

    val eventStreamHealthMonitor: EventStreamHealthMonitor
        get() = supplementSource.eventStreamHealthMonitor()

    val epgManager: EpgManager
        get() = _epgManager ?: error("Gateway components not initialized")

    @Volatile
    var activeDaddyLiveClient: com.thothassistant.stepdaddy.gateway.upstream.DaddyLiveClient? = null

    fun daddyLiveChannels(): List<com.thothassistant.stepdaddy.gateway.model.Channel> {
        activeDaddyLiveClient?.channels?.takeIf { it.isNotEmpty() }?.let { return it }
        return runCatching {
            com.thothassistant.stepdaddy.gateway.upstream.DaddyLiveChannelDiskCache.read(
                context = this,
                metaStore = _channelMetaStore,
                epgChannelMapper = _epgChannelMapper,
            )
        }.getOrDefault(emptyList())
    }

    private var _appUpdateCoordinator: com.thothassistant.stepdaddy.gateway.update.AppUpdateCoordinator? = null

    val appUpdateCoordinator: com.thothassistant.stepdaddy.gateway.update.AppUpdateCoordinator
        get() = _appUpdateCoordinator
            ?: com.thothassistant.stepdaddy.gateway.update.AppUpdateCoordinator(
                this,
                gatewayEnvironment,
                domainRelayManager,
                vodCatalogRelayManager,
                runtimeTuneManager,
            ).also { _appUpdateCoordinator = it }

    private var _domainRelayManager: com.thothassistant.stepdaddy.gateway.relay.DomainRelayManager? = null

    val domainRelayManager: com.thothassistant.stepdaddy.gateway.relay.DomainRelayManager
        get() = _domainRelayManager
            ?: com.thothassistant.stepdaddy.gateway.relay.DomainRelayManager(
                this,
                gatewayEnvironment,
            ).also { manager ->
                _domainRelayManager = manager
                manager.applyCachedIfPresent()
            }

    private var _vodCatalogRelayManager: com.thothassistant.stepdaddy.gateway.relay.VodCatalogRelayManager? = null

    val vodCatalogRelayManager: com.thothassistant.stepdaddy.gateway.relay.VodCatalogRelayManager
        get() = _vodCatalogRelayManager
            ?: com.thothassistant.stepdaddy.gateway.relay.VodCatalogRelayManager(
                this,
                gatewayEnvironment,
            ).also { manager ->
                _vodCatalogRelayManager = manager
                manager.applyCachedIfPresent()
            }

    private var _runtimeTuneManager: com.thothassistant.stepdaddy.gateway.diagnostics.RuntimeTuneManager? = null

    val runtimeTuneManager: com.thothassistant.stepdaddy.gateway.diagnostics.RuntimeTuneManager
        get() = _runtimeTuneManager
            ?: com.thothassistant.stepdaddy.gateway.diagnostics.RuntimeTuneManager(
                this,
            ).also { manager ->
                _runtimeTuneManager = manager
                manager.applyCachedIfPresent()
            }

    private var _tiviMateUpdateCoordinator:
        com.thothassistant.stepdaddy.gateway.update.TiviMateUpdateCoordinator? = null

    val tiviMateUpdateCoordinator: com.thothassistant.stepdaddy.gateway.update.TiviMateUpdateCoordinator
        get() = _tiviMateUpdateCoordinator
            ?: com.thothassistant.stepdaddy.gateway.update.TiviMateUpdateCoordinator(
                this,
                gatewayEnvironment,
            ).also { _tiviMateUpdateCoordinator = it }

    override fun onCreate() {
        super.onCreate()
        // Keep Application.onCreate minimal — heavy init during BOOT_COMPLETED ANRs the
        // process before WorkManager can bind SystemJobService (FUSA sticks).
        GatewayNotifier.createChannels(this)
        gatewayEnvironment = GatewayEnvironment(this)
        gatewayEnvironment.clearBootStaleState()
        // Apply last-good domain relay before any upstream work (no network).
        domainRelayManager.applyCachedIfPresent()
        vodCatalogRelayManager.applyCachedIfPresent()
        runtimeTuneManager.applyCachedIfPresent()

        if (gatewayEnvironment.startOnBoot) {
            ScreenWakeRegistrar.register(this)
            bootKickExecutor.execute {
                if (LowRamTvDevice.needsMemoryLite(this@GatewayApp)) {
                    // Low-RAM sticks: BootReceiver owns the delayed start. Only arm keep-alive
                    // here so Application.onCreate does not race heavy init during boot.
                    GatewayStartHelper.scheduleFireBootFallbacks(this@GatewayApp)
                } else {
                    GatewayStartHelper.startIfNeeded(this@GatewayApp, "Application", allowReschedule = false)
                }
            }
        }

        appScope.launch { initComponentsIfNeeded() }
    }

    suspend fun awaitComponents() {
        initComponentsIfNeeded()
        componentsReady.await()
    }

    private suspend fun initComponentsIfNeeded() {
        if (_epgManager != null) {
            if (!componentsReady.isCompleted) componentsReady.complete(Unit)
            return
        }
        initMutex.withLock {
            if (_epgManager != null) return@withLock
            withContext(Dispatchers.IO) {
                coroutineScope {
                    _playlistCache = PlaylistCache()
                    val storeDeferred = async { EpgStore(this@GatewayApp) }
                    val mapperDeferred = async { EpgChannelMapper(this@GatewayApp) }
                    val metaDeferred = async { ChannelMetaStore(this@GatewayApp) }
                    val categoryDeferred = async {
                        CategoryOverrideStore.ensureLoaded(this@GatewayApp)
                    }
                    val nameIndexDeferred = async { IptvOrgNameIndex(this@GatewayApp) }
                    val logoDeferred = async { LogoResolver(this@GatewayApp) }
                    val bridgeDeferred = async { EpgShareIdBridge(this@GatewayApp) }

                    val store = storeDeferred.await()
                    val mapper = mapperDeferred.await()
                    val meta = metaDeferred.await()
                    categoryDeferred.await()
                    val nameIndex = nameIndexDeferred.await()
                    val logo = logoDeferred.await()
                    val bridge = bridgeDeferred.await()

                    _epgChannelMapper = mapper
                    _iptvOrgNameIndex = nameIndex
                    _tvgIdResolver = TvgIdResolver(nameIndex, mapper)
                    _epgShareIdBridge = bridge
                    _channelMetaStore = meta
                    _logoResolver = logo
                    _supplementSource = SupplementSource(
                        this@GatewayApp,
                        gatewayEnvironment,
                        nameIndex = nameIndex,
                        epgChannelMapper = mapper,
                        logoResolver = logo,
                        channelMetaStore = meta,
                    )
                    val tvtvFetcher = TvtvUsEpgFetcher(this@GatewayApp, store)
                    val us2Premium = Us2PremiumEpgCatalog(this@GatewayApp, store)
                    _epgManager = EpgManager(
                        store,
                        mapper,
                        _supplementSource!!,
                        bridge,
                        tvtvFetcher,
                        us2Premium,
                        isGatewayEpgEnabled = { gatewayEnvironment.gatewayEpgEnabled },
                    )
                }
            }
        }
        if (!componentsReady.isCompleted) {
            componentsReady.complete(Unit)
        }
        // Low-RAM sticks: skip post-init EPG invalidate — rebuild spikes RAM and trips LMK.
        if (!LowRamTvDevice.needsMemoryLite(this)) {
            appScope.launch(Dispatchers.IO) {
                val store = EpgStore(this@GatewayApp)
                maybeInvalidateEpgForBridgeFix(store)
                val mapper = _epgChannelMapper ?: return@launch
                if (mapper.mappingMigrationApplied) {
                    store.invalidateBuild()
                    Log.i("GatewayApp", "EPG rebuild scheduled after channel mapping correction")
                }
            }
        }
    }

    private fun maybeInvalidateEpgForBridgeFix(store: EpgStore) {
        val prefs = getSharedPreferences("epg", MODE_PRIVATE)
        val key = "id_bridge_lifetime_fix_v1"
        if (prefs.getBoolean(key, false)) return
        prefs.edit().putBoolean(key, true).apply()
        store.invalidateBuild()
        Log.i("GatewayApp", "EPG rebuild scheduled after Lifetime/USA bridge correction")
    }
}
