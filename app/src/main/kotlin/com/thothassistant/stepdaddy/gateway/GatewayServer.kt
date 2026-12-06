package com.thothassistant.stepdaddy.gateway

import android.content.Context
import com.thothassistant.stepdaddy.gateway.admin.GatewayAdminActions
import com.thothassistant.stepdaddy.gateway.epg.EpgManager
import com.thothassistant.stepdaddy.gateway.routes.AdminRoutes
import com.thothassistant.stepdaddy.gateway.routes.ContentRoutes
import com.thothassistant.stepdaddy.gateway.routes.DebugRoutes
import com.thothassistant.stepdaddy.gateway.network.createGatewayNetworkPlugin
import com.thothassistant.stepdaddy.gateway.network.GatewayNetworkGuard
import com.thothassistant.stepdaddy.gateway.routes.DlhdEventStreamRoutes
import com.thothassistant.stepdaddy.gateway.routes.EpgRoutes
import com.thothassistant.stepdaddy.gateway.routes.HealthRoutes
import com.thothassistant.stepdaddy.gateway.routes.LogoRoutes
import com.thothassistant.stepdaddy.gateway.routes.MoviesRoutes
import com.thothassistant.stepdaddy.gateway.routes.SeriesRoutes
import com.thothassistant.stepdaddy.gateway.routes.XtreamApiRoutes
import com.thothassistant.stepdaddy.gateway.routes.NtvStreamRoutes
import com.thothassistant.stepdaddy.gateway.routes.DuloStreamRoutes
import com.thothassistant.stepdaddy.gateway.routes.VodStreamRoutes
import com.thothassistant.stepdaddy.gateway.upstream.DuloCxLiveResolver
import com.thothassistant.stepdaddy.gateway.upstream.MovieboxSession
import com.thothassistant.stepdaddy.gateway.upstream.MovieboxStreamResolver
import com.thothassistant.stepdaddy.gateway.upstream.VidsrcMovieResolver
import com.thothassistant.stepdaddy.gateway.upstream.VodMovieResolver
import com.thothassistant.stepdaddy.gateway.upstream.VodStreamCache
import com.thothassistant.stepdaddy.gateway.routes.PlaylistPaths
import com.thothassistant.stepdaddy.gateway.routes.PlaylistRoutes
import com.thothassistant.stepdaddy.gateway.routes.SupplementFallbackStreamRoutes
import com.thothassistant.stepdaddy.gateway.routes.StreamRoutes
import com.thothassistant.stepdaddy.gateway.routes.StremioRoutes
import com.thothassistant.stepdaddy.gateway.routes.TiviMateRoutes
import com.thothassistant.stepdaddy.gateway.routes.UiRoutes
import com.thothassistant.stepdaddy.gateway.upstream.DaddyLiveClient
import com.thothassistant.stepdaddy.gateway.upstream.GatewayConfig
import com.thothassistant.stepdaddy.gateway.upstream.NtvCxCdnLiveResolver
import com.thothassistant.stepdaddy.gateway.upstream.PlaylistCache
import io.ktor.serialization.kotlinx.json.json
import io.ktor.server.application.call
import io.ktor.server.application.install
import io.ktor.server.cio.CIO
import io.ktor.server.engine.ApplicationEngine
import io.ktor.server.engine.embeddedServer
import io.ktor.server.plugins.contentnegotiation.ContentNegotiation
import io.ktor.server.routing.delete
import io.ktor.server.routing.get
import io.ktor.server.routing.head
import io.ktor.server.routing.patch
import io.ktor.server.routing.post
import io.ktor.server.routing.put
import io.ktor.server.routing.route
import io.ktor.server.routing.routing
import io.ktor.http.HttpStatusCode
import io.ktor.server.response.respondRedirect
import io.ktor.server.response.respondText
import java.io.File
import kotlinx.serialization.json.Json

class GatewayServer(
    context: Context,
    private val environment: GatewayEnvironment,
    private val client: DaddyLiveClient,
    private val epgManager: EpgManager,
    private val logoResolver: com.thothassistant.stepdaddy.gateway.upstream.LogoResolver,
    private val channelMetaStore: com.thothassistant.stepdaddy.gateway.upstream.ChannelMetaStore,
    private val supplementSource: com.thothassistant.stepdaddy.gateway.upstream.SupplementSource,
    private val playlistCache: PlaylistCache,
    private val adminActions: GatewayAdminActions? = null,
) {
    private val appContext = context.applicationContext
    private val uiRoutes = UiRoutes(appContext, logoResolver)
    private var playlistRoutes: PlaylistRoutes? = null
    private val fallbackSvg: ByteArray =
        appContext.assets.open("ui/default-channel.svg").use { it.readBytes() }
    private val logoRoutes = LogoRoutes(File(appContext.filesDir, "logo-cache"), fallbackSvg)
    @Volatile
    private var engine: ApplicationEngine? = null

    val isRunning: Boolean
        get() = engine != null

    fun start() {
        if (engine != null) return
        val healthRoutes = HealthRoutes(
            appContext,
            environment,
            client,
            epgManager,
            supplementSource,
            playlistCache,
        )
        val tiviMateRoutes = TiviMateRoutes(appContext, environment)
        val routes = PlaylistRoutes(
            environment,
            client,
            logoResolver,
            channelMetaStore,
            supplementSource,
            playlistCache,
            supplementSource.dlhdEventHealthStore(),
        )
        playlistRoutes = routes
        val fireLite = LowRamTvDevice.needsMemoryLite(appContext)
        val streamRoutes = StreamRoutes(environment, client)
        val dlhdEventStreamRoutes = DlhdEventStreamRoutes(appContext, environment, supplementSource, client)
        val ntvHttp = if (fireLite) {
            FireMemoryGuard.compactHttpClient()
        } else {
            NtvCxCdnLiveResolver.defaultClient()
        }
        val ntvResolver = NtvCxCdnLiveResolver(ntvHttp)
        val duloResolver = DuloCxLiveResolver(
            if (fireLite) FireMemoryGuard.compactHttpClient() else DuloCxLiveResolver.defaultClient(),
            accessTokenProvider = { environment.supplementDuloCxAccessToken },
        )
        val supplementFallbackRoutes = SupplementFallbackStreamRoutes(
            environment,
            supplementSource,
            client,
            ntvResolver,
            duloResolver,
        )
        val ntvStreamRoutes = NtvStreamRoutes(
            environment,
            supplementSource,
            ntvResolver,
        )
        val duloStreamRoutes = DuloStreamRoutes(
            environment,
            supplementSource,
            duloResolver,
        )
        val vodStreamCache = VodStreamCache()
        val vodHttpClient = if (fireLite) {
            FireMemoryGuard.compactHttpClient()
        } else {
            VidsrcMovieResolver.defaultClient()
        }
        val vodMovieResolver = VodMovieResolver(
            VidsrcMovieResolver(vodHttpClient),
            MovieboxStreamResolver(MovieboxSession(vodHttpClient)),
        )
        val vodStreamRoutes = VodStreamRoutes(
            environment,
            supplementSource,
            vodMovieResolver,
            vodStreamCache,
            vodHttpClient,
        )
        val moviesRoutes = MoviesRoutes(environment, supplementSource)
        val seriesRoutes = SeriesRoutes(environment, supplementSource)
        val xtreamApiRoutes = XtreamApiRoutes(environment, client, supplementSource)
        val contentHttp = FireMemoryGuard.compactHttpClient(
            connectSec = GatewayConfig.UPSTREAM_CONNECT_TIMEOUT_SEC,
            readSec = GatewayConfig.UPSTREAM_READ_TIMEOUT_SEC,
            writeSec = GatewayConfig.UPSTREAM_WRITE_TIMEOUT_SEC,
            callSec = GatewayConfig.UPSTREAM_CALL_TIMEOUT_SEC,
        )
        val contentRoutes = ContentRoutes(environment, client, contentHttp)
        val debugRoutes = DebugRoutes(environment, client, contentHttp)
        val stremioRoutes = StremioRoutes(environment, client, supplementSource)
        val epgRoutes = EpgRoutes(client, epgManager, supplementSource)
        val adminRoutes = adminActions?.let { AdminRoutes(it) }

        val bindHost = GatewayNetworkGuard.bindHost(environment.networkAccessMode)
        val gatewayEnvironment = environment
        try {
            engine = embeddedServer(
            CIO,
            host = bindHost,
            port = environment.port,
            configure = {
                // Keep client connections open through slow resportz fetches (Python allows 60s+).
                // Fire Stick: shorter idle + fewer workers to cut native/thread RAM.
                connectionIdleTimeoutSeconds = if (fireLite) 60 else 300
                reuseAddress = true
            },
        ) {
            install(ContentNegotiation) {
                json(Json { ignoreUnknownKeys = true })
            }
            install(createGatewayNetworkPlugin(gatewayEnvironment))
            routing {
                get("/health") {
                    healthRoutes.health(call)
                }
                route("/debug") {
                    get("/diagnostics") { debugRoutes.diagnostics(call) }
                    get("/config") { debugRoutes.getConfig(call) }
                    put("/config") { debugRoutes.putConfig(call) }
                    post("/config") { debugRoutes.putConfig(call) }
                    post("/config/reset") { debugRoutes.resetConfig(call) }
                    post("/counters/reset") { debugRoutes.resetCounters(call) }
                    post("/cache/purge") { debugRoutes.purgeCaches(call) }
                    // Android toybox/curl often stalls on empty POST bodies; GET is fine for debug.
                    get("/cache/purge") { debugRoutes.purgeCaches(call) }
                    get("/probe") { debugRoutes.probe(call) }
                }
                get("/tivimate-setup") {
                    healthRoutes.tivimateSetup(call)
                }
                get("/streamvault-setup") {
                    healthRoutes.streamvaultSetup(call)
                }
                post("/tivimate-events") {
                    tiviMateRoutes.postEvent(call)
                }
                get("/tivimate-events") {
                    tiviMateRoutes.getEvents(call)
                }
                get("/tivimate-handshake") {
                    tiviMateRoutes.handshake(call)
                }
                get("/tivimate-state") {
                    tiviMateRoutes.state(call)
                }
                route(PlaylistPaths.TIVIMATE) {
                    get { routes.tivimateUserPlaylist(call) }
                    head { routes.tivimateUserPlaylist(call) }
                }
                route(PlaylistPaths.TIVIMATE_M3U8) {
                    get { routes.tivimateUserPlaylist(call) }
                    head { routes.tivimateUserPlaylist(call) }
                }
                route(PlaylistPaths.TIVIMATE_BARE) {
                    get { routes.tivimateUserPlaylist(call) }
                    head { routes.tivimateUserPlaylist(call) }
                }
                route(PlaylistPaths.TIVIMATE_SMART) {
                    get { routes.tivimateSmartUserPlaylist(call) }
                    head { routes.tivimateSmartUserPlaylist(call) }
                }
                route(PlaylistPaths.TIVIMATE_SMART_M3U8) {
                    get { routes.tivimateSmartUserPlaylist(call) }
                    head { routes.tivimateSmartUserPlaylist(call) }
                }
                route(PlaylistPaths.TIVIMATE_SMART_BARE) {
                    get { routes.tivimateSmartUserPlaylist(call) }
                    head { routes.tivimateSmartUserPlaylist(call) }
                }
                route(PlaylistPaths.STREAMVAULT) {
                    get { routes.streamVaultUserPlaylist(call) }
                    head { routes.streamVaultUserPlaylist(call) }
                }
                route(PlaylistPaths.STREAMVAULT_M3U8) {
                    get { routes.streamVaultUserPlaylist(call) }
                    head { routes.streamVaultUserPlaylist(call) }
                }
                route(PlaylistPaths.VLC) {
                    get { routes.vlcUserPlaylist(call) }
                    head { routes.vlcUserPlaylist(call) }
                }
                route(PlaylistPaths.VLC_M3U8) {
                    get { routes.vlcUserPlaylist(call) }
                    head { routes.vlcUserPlaylist(call) }
                }
                route(PlaylistPaths.TIVIMATE_LEGACY) {
                    get { routes.tivimateUserPlaylist(call) }
                    head { routes.tivimateUserPlaylist(call) }
                }
                route(PlaylistPaths.TIVIMATE_SETUP) {
                    get { routes.tivimateSetupPlaylist(call) }
                    head { routes.tivimateSetupPlaylist(call) }
                }
                route(PlaylistPaths.STREAMVAULT_SETUP) {
                    get { routes.streamVaultSetupPlaylist(call) }
                    head { routes.streamVaultSetupPlaylist(call) }
                }
                route(PlaylistPaths.STREAMVAULT_LEGACY) {
                    get { routes.streamVaultUserPlaylist(call) }
                    head { routes.streamVaultUserPlaylist(call) }
                }
                route("/tivimate-stream/{channelId}.m3u8") {
                    get {
                        val channelId = call.parameters["channelId"].orEmpty()
                        if (channelId.startsWith("dlhd-event-")) {
                            val token = channelId.removePrefix("dlhd-event-")
                            dlhdEventStreamRoutes.eventStreamMaster(call, token)
                        } else {
                            // Fast path: always direct DaddyLive resolve (media playlist).
                            // Multi-variant consolidate masters live on /tivimate-smart-stream.
                            streamRoutes.tivimateStream(call, channelId)
                        }
                    }
                    head {
                        val channelId = call.parameters["channelId"].orEmpty()
                        if (channelId.startsWith("dlhd-event-")) {
                            val token = channelId.removePrefix("dlhd-event-")
                            dlhdEventStreamRoutes.eventStreamMaster(call, token)
                        } else {
                            streamRoutes.tivimateStream(call, channelId)
                        }
                    }
                }
                route("/tivimate-smart-stream/{channelId}.m3u8") {
                    get {
                        val channelId = call.parameters["channelId"].orEmpty()
                        if (channelId.startsWith("dlhd-event-")) {
                            val token = channelId.removePrefix("dlhd-event-")
                            dlhdEventStreamRoutes.eventStreamMaster(call, token)
                        } else if (supplementSource.daddyChannelFallbacks(channelId).isNotEmpty()) {
                            supplementFallbackRoutes.daddyMaster(call, channelId)
                        } else {
                            streamRoutes.tivimateStream(call, channelId)
                        }
                    }
                    head {
                        val channelId = call.parameters["channelId"].orEmpty()
                        if (channelId.startsWith("dlhd-event-")) {
                            val token = channelId.removePrefix("dlhd-event-")
                            dlhdEventStreamRoutes.eventStreamMaster(call, token)
                        } else if (supplementSource.daddyChannelFallbacks(channelId).isNotEmpty()) {
                            supplementFallbackRoutes.daddyMaster(call, channelId)
                        } else {
                            streamRoutes.tivimateStream(call, channelId)
                        }
                    }
                }
                route("/daddy-fallback/{channelId}/{index}.m3u8") {
                    get {
                        val channelId = call.parameters["channelId"].orEmpty()
                        val index = call.parameters["index"]?.toIntOrNull() ?: 0
                        supplementFallbackRoutes.daddyMirror(call, channelId, index)
                    }
                    head {
                        val channelId = call.parameters["channelId"].orEmpty()
                        val index = call.parameters["index"]?.toIntOrNull() ?: 0
                        supplementFallbackRoutes.daddyMirror(call, channelId, index)
                    }
                }
                route("/supplement-stream/{supplementId}/master.m3u8") {
                    get {
                        val id = SupplementFallbackStreamRoutes.decodeId(call.parameters["supplementId"].orEmpty())
                        supplementFallbackRoutes.supplementMaster(call, id)
                    }
                    head {
                        val id = SupplementFallbackStreamRoutes.decodeId(call.parameters["supplementId"].orEmpty())
                        supplementFallbackRoutes.supplementMaster(call, id)
                    }
                }
                route("/supplement-stream/{supplementId}/{index}.m3u8") {
                    get {
                        val id = SupplementFallbackStreamRoutes.decodeId(call.parameters["supplementId"].orEmpty())
                        val index = call.parameters["index"]?.toIntOrNull() ?: 0
                        supplementFallbackRoutes.supplementMirror(call, id, index)
                    }
                    head {
                        val id = SupplementFallbackStreamRoutes.decodeId(call.parameters["supplementId"].orEmpty())
                        val index = call.parameters["index"]?.toIntOrNull() ?: 0
                        supplementFallbackRoutes.supplementMirror(call, id, index)
                    }
                }
                route("/dlhd-event-mirror/{token}/{index}.m3u8") {
                    get {
                        val token = call.parameters["token"].orEmpty()
                        val index = call.parameters["index"]?.toIntOrNull() ?: 0
                        dlhdEventStreamRoutes.eventMirrorStream(call, token, index)
                    }
                    head {
                        val token = call.parameters["token"].orEmpty()
                        val index = call.parameters["index"]?.toIntOrNull() ?: 0
                        dlhdEventStreamRoutes.eventMirrorStream(call, token, index)
                    }
                }
                route("/ntv-stream/{token}.m3u8") {
                    get { ntvStreamRoutes.tivimateStream(call, call.parameters["token"].orEmpty()) }
                    head { ntvStreamRoutes.tivimateStream(call, call.parameters["token"].orEmpty()) }
                }
                route("/dulo-stream/{channelId}.m3u8") {
                    get { duloStreamRoutes.stream(call, call.parameters["channelId"].orEmpty()) }
                    head { duloStreamRoutes.stream(call, call.parameters["channelId"].orEmpty()) }
                }
                route("/vod/movie/{tmdbId}.m3u8") {
                    get { vodStreamRoutes.movieStream(call, call.parameters["tmdbId"].orEmpty()) }
                    head { vodStreamRoutes.movieStream(call, call.parameters["tmdbId"].orEmpty()) }
                }
                route("/vod/movie/{tmdbId}.mp4") {
                    get { vodStreamRoutes.movieStream(call, call.parameters["tmdbId"].orEmpty()) }
                    head { vodStreamRoutes.movieStream(call, call.parameters["tmdbId"].orEmpty()) }
                }
                route("/vod/series/{tmdbId}/{season}/{episode}.m3u8") {
                    get {
                        vodStreamRoutes.seriesStream(
                            call,
                            call.parameters["tmdbId"].orEmpty(),
                            call.parameters["season"].orEmpty(),
                            call.parameters["episode"].orEmpty(),
                        )
                    }
                    head {
                        vodStreamRoutes.seriesStream(
                            call,
                            call.parameters["tmdbId"].orEmpty(),
                            call.parameters["season"].orEmpty(),
                            call.parameters["episode"].orEmpty(),
                        )
                    }
                }
                route("/vod/series/{tmdbId}/{season}/{episode}.mp4") {
                    get {
                        vodStreamRoutes.seriesStream(
                            call,
                            call.parameters["tmdbId"].orEmpty(),
                            call.parameters["season"].orEmpty(),
                            call.parameters["episode"].orEmpty(),
                        )
                    }
                    head {
                        vodStreamRoutes.seriesStream(
                            call,
                            call.parameters["tmdbId"].orEmpty(),
                            call.parameters["season"].orEmpty(),
                            call.parameters["episode"].orEmpty(),
                        )
                    }
                }
                get("/movies") {
                    if (gatewayEnvironment.supplementTmdbMoviesEnabled) {
                        moviesRoutes.list(call)
                    } else {
                        moviesRoutes.disabled(call)
                    }
                }
                get("/series") {
                    if (gatewayEnvironment.supplementTmdbMoviesEnabled) {
                        seriesRoutes.list(call)
                    } else {
                        seriesRoutes.disabled(call)
                    }
                }
                get("/player_api.php") {
                    xtreamApiRoutes.playerApi(call)
                }
                get("/get.php") {
                    routes.xtreamGetPhp(call)
                }
                head("/get.php") {
                    routes.xtreamGetPhp(call)
                }
                // Use a single path segment ({streamFile}) — Ktor 2.x does not reliably capture
                // {streamId}.{ext} in one segment (streamId was always empty → /tivimate-stream/.m3u8).
                route("/live/{user}/{pass}/{streamFile}") {
                    get {
                        val user = call.parameters["user"].orEmpty()
                        val pass = call.parameters["pass"].orEmpty()
                        if (!gatewayEnvironment.isXtreamAuthorized(user, pass)) {
                            call.respondText("Authentication failed", status = HttpStatusCode.Unauthorized)
                            return@get
                        }
                        val streamId = xtreamStreamId(call.parameters["streamFile"].orEmpty())
                        if (streamId.isEmpty()) {
                            call.respondText("stream not found", status = HttpStatusCode.NotFound)
                            return@get
                        }
                        call.respondRedirect("/tivimate-stream/$streamId.m3u8", permanent = false)
                    }
                    head {
                        val user = call.parameters["user"].orEmpty()
                        val pass = call.parameters["pass"].orEmpty()
                        if (!gatewayEnvironment.isXtreamAuthorized(user, pass)) {
                            call.respondText("", status = HttpStatusCode.Unauthorized)
                            return@head
                        }
                        val streamId = xtreamStreamId(call.parameters["streamFile"].orEmpty())
                        if (streamId.isEmpty()) {
                            call.respondText("", status = HttpStatusCode.NotFound)
                            return@head
                        }
                    }
                }
                route("/movie/{user}/{pass}/{streamFile}") {
                    get {
                        val user = call.parameters["user"].orEmpty()
                        val pass = call.parameters["pass"].orEmpty()
                        if (!gatewayEnvironment.isXtreamAuthorized(user, pass)) {
                            call.respondText("Authentication failed", status = HttpStatusCode.Unauthorized)
                            return@get
                        }
                        val id = xtreamStreamId(call.parameters["streamFile"].orEmpty())
                        if (id.isEmpty()) {
                            call.respondText("stream not found", status = HttpStatusCode.NotFound)
                            return@get
                        }
                        call.respondRedirect("/vod/movie/$id.m3u8", permanent = false)
                    }
                }
                route("/series/{user}/{pass}/{streamFile}") {
                    get {
                        val user = call.parameters["user"].orEmpty()
                        val pass = call.parameters["pass"].orEmpty()
                        if (!gatewayEnvironment.isXtreamAuthorized(user, pass)) {
                            call.respondText("Authentication failed", status = HttpStatusCode.Unauthorized)
                            return@get
                        }
                        val idPart = xtreamStreamId(call.parameters["streamFile"].orEmpty())
                        val parts = idPart.split('.')
                        if (parts.size >= 3 && parts[0].isNotEmpty()) {
                            call.respondRedirect(
                                "/vod/series/${parts[0]}/${parts[1]}/${parts[2]}.m3u8",
                                permanent = false,
                            )
                        } else {
                            call.respondText("stream not found", status = HttpStatusCode.NotFound)
                        }
                    }
                }
                route("/dlhd-event-stream/{token}.m3u8") {
                    get { dlhdEventStreamRoutes.eventStream(call, call.parameters["token"].orEmpty()) }
                    head { dlhdEventStreamRoutes.eventStream(call, call.parameters["token"].orEmpty()) }
                }
                route("/dlhd-event-guide/{slug}.html") {
                    get { dlhdEventStreamRoutes.guidePage(call, call.parameters["slug"].orEmpty()) }
                    head { dlhdEventStreamRoutes.guidePage(call, call.parameters["slug"].orEmpty()) }
                }
                route("/dlhd-event-guide/{slug}.m3u8") {
                    get { dlhdEventStreamRoutes.guideStream(call, call.parameters["slug"].orEmpty()) }
                    head { dlhdEventStreamRoutes.guideStream(call, call.parameters["slug"].orEmpty()) }
                }
                route("/dlhd-event-guide/{slug}.mp4") {
                    get { dlhdEventStreamRoutes.guideMp4(call, call.parameters["slug"].orEmpty()) }
                    head { dlhdEventStreamRoutes.guideMp4(call, call.parameters["slug"].orEmpty()) }
                }
                route("/dlhd-event-guide/slate.m3u8") {
                    get { dlhdEventStreamRoutes.guideStreamLegacy(call) }
                    head { dlhdEventStreamRoutes.guideStreamLegacy(call) }
                }
                route("/stream/{channelId}.m3u8") {
                    get { streamRoutes.genericStream(call, call.parameters["channelId"].orEmpty()) }
                    head { streamRoutes.genericStream(call, call.parameters["channelId"].orEmpty()) }
                }
                get("/content/{path}") {
                    contentRoutes.content(call, call.parameters["path"].orEmpty())
                }
                get("/vod-content/{url}/{referer}") {
                    contentRoutes.vodContent(
                        call,
                        call.parameters["url"].orEmpty(),
                        call.parameters["referer"].orEmpty(),
                    )
                }
                get("/key/{url}/{host}") {
                    contentRoutes.key(
                        call,
                        call.parameters["url"].orEmpty(),
                        call.parameters["host"].orEmpty(),
                    )
                }
                // Embedded Stremio Live TV addon (install: {base}/stremio/manifest.json)
                get("/stremio/manifest.json") { stremioRoutes.manifest(call) }
                get("/stremio/catalog/tv/{id}.json") { stremioRoutes.catalog(call) }
                get("/stremio/catalog/tv/{id}/{extra}") { stremioRoutes.catalog(call) }
                get("/stremio/meta/tv/{id}") { stremioRoutes.meta(call) }
                get("/stremio/stream/tv/{id}") { stremioRoutes.stream(call) }
                get("/stremio/health") { stremioRoutes.health(call) }
                route("/epg.xml") {
                    get { epgRoutes.epgXml(call) }
                    head { epgRoutes.epgXml(call) }
                }
                route("/epg.xml.gz") {
                    get { epgRoutes.epgXmlGzip(call) }
                    head { epgRoutes.epgXmlGzip(call) }
                }
                route("/sports-epg.xml") {
                    get { epgRoutes.sportsEpgXml(call) }
                    head { epgRoutes.sportsEpgXml(call) }
                }
                get("/logo/{token}") {
                    logoRoutes.logo(call, call.parameters["token"].orEmpty())
                }
                get("/ui/default-channel.svg") {
                    uiRoutes.defaultChannelLogo(call)
                }
                get("/ui/channel/{token}.svg") {
                    uiRoutes.channelPlaceholder(call, call.parameters["token"].orEmpty())
                }
                adminRoutes?.let { admin ->
                    route("/api/v1") {
                        get { admin.discovery(call) }
                        get("/settings") { admin.getSettings(call) }
                        patch("/settings") { admin.patchSettings(call) }
                        get("/channels") { admin.searchChannels(call) }
                        post("/actions/refresh-channels") { admin.refreshChannels(call) }
                        post("/actions/refresh-supplements") { admin.refreshSupplements(call) }
                        post("/actions/refresh-epg") { admin.refreshEpg(call) }
                        post("/actions/refresh-logos") { admin.refreshLogos(call) }
                        post("/actions/refresh-tvg-ids") { admin.refreshTvgIds(call) }
                        post("/actions/prewarm-playlist") { admin.prewarmPlaylist(call) }
                        post("/overrides/logo") { admin.setLogoOverride(call) }
                        delete("/overrides/logo") { admin.clearLogoOverride(call) }
                        post("/overrides/epg-name") { admin.setEpgNameOverride(call) }
                        post("/overrides/epg-id") { admin.setEpgIdOverride(call) }
                        get("/resolve/logo") { admin.resolveLogo(call) }
                        get("/resolve/epg") { admin.resolveEpg(call) }
                        get("/resolve/stream") { admin.resolveStream(call) }
                        get("/channels/{id}") { admin.getChannel(call) }
                        get("/categories/audit") { admin.categoryAudit(call) }
                        post("/actions/stop") { admin.stopGateway(call) }
                        post("/actions/restart") { admin.restartGateway(call) }
                        get("/assets/{type}") { admin.exportAssets(call) }
                        post("/assets/{type}") { admin.importAssets(call) }
                        delete("/assets/{type}") { admin.clearAssets(call) }
                        post("/import/epg-csv") { admin.importEpgCsv(call) }
                        post("/categories/move") { admin.moveCategories(call) }
                        post("/overrides/category") { admin.setCategoryOverride(call) }
                        delete("/overrides/category") { admin.clearCategoryOverride(call) }
                        get("/backups") { admin.listBackups(call) }
                        post("/backups/attach") { admin.attachBackup(call) }
                        post("/backups/remove") { admin.removeBackup(call) }
                    }
                }
            }
        }.start(wait = false)
            android.util.Log.i(
                "GatewayServer",
                "Listening on $bindHost:${environment.port} mode=${environment.networkAccessMode}",
            )
        } catch (exc: Exception) {
            engine = null
            val hint = if (GatewayPackageGuard.isPortBindFailure(exc)) {
                GatewayPackageGuard.portConflictHint(appContext, environment.port)
            } else {
                ""
            }
            android.util.Log.e(
                "GatewayServer",
                "Failed to bind port ${environment.port}. $hint",
                exc,
            )
            throw exc
        }
    }

    fun prewarmPlaylist() {
        playlistRoutes?.schedulePrewarm()
    }

    fun stop() {
        engine?.stop(gracePeriodMillis = 500, timeoutMillis = 2_000)
        engine = null
        playlistRoutes = null
    }

    companion object {
        /** Strip `.ts` / `.m3u8` / etc. from an Xtream live/VOD path segment. */
        internal fun xtreamStreamId(streamFile: String): String {
            val trimmed = streamFile.trim().trimStart('/')
            if (trimmed.isEmpty()) return ""
            val dot = trimmed.lastIndexOf('.')
            // dot == 0 → leading-dot only (".m3u8"); treat as missing id
            if (dot <= 0) return if (dot == 0) "" else trimmed
            return trimmed.substring(0, dot)
        }
    }
}
