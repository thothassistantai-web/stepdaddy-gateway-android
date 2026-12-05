package com.thothassistant.stepdaddy.gateway.model

import kotlinx.serialization.Serializable

@Serializable
data class AdminDiscovery(
    val version: String,
    val api: String = "stepdaddy-gateway-admin/v1",
    val baseUrl: String,
    val endpoints: List<AdminEndpoint> = emptyList(),
)

@Serializable
data class AdminEndpoint(
    val method: String,
    val path: String,
    val description: String,
)

@Serializable
data class AdminActionResult(
    val ok: Boolean,
    val action: String,
    val message: String = "",
    val channels: Int? = null,
    val supplements: Int? = null,
    val assigned: Int? = null,
    val scanned: Int? = null,
    val requiresRestart: Boolean = false,
)

@Serializable
data class AdminChannelSummary(
    val id: String,
    val name: String,
    val groupTitle: String,
    val countryCode: String,
    val tvgId: String? = null,
    val source: String,
)

@Serializable
data class AdminChannelSearchResult(
    val query: String,
    val count: Int,
    val channels: List<AdminChannelSummary>,
)

@Serializable
data class AdminSettingsSnapshot(
    val port: Int,
    val networkAccessMode: String,
    val gatewayName: String,
    val dlhdBaseUrl: String,
    val mirrorUrls: List<String>,
    val supplementSportsEnabled: Boolean,
    val supplementIptvOrgEnabled: Boolean,
    val supplementNtvCxEnabled: Boolean,
    val supplementAdultSwimEnabled: Boolean,
    val supplementFreeTvEnabled: Boolean,
    val supplementGlobalFreeTvEnabled: Boolean,
    val supplementDuloCxEnabled: Boolean,
    val supplementTmdbMoviesEnabled: Boolean,
    val gatewayEpgEnabled: Boolean,
    val externalEpgUrl: String,
    val iptvOrgEpgEnabled: Boolean,
    val iptvOrgEpgUrl: String,
    val startOnBoot: Boolean,
    val autoStartOnLaunch: Boolean,
    val autoLaunchTiviMate: Boolean,
)

@Serializable
data class AdminSettingsPatch(
    val port: Int? = null,
    val networkAccessMode: String? = null,
    val gatewayName: String? = null,
    val dlhdBaseUrl: String? = null,
    val mirrorUrls: List<String>? = null,
    val supplementSportsEnabled: Boolean? = null,
    val supplementIptvOrgEnabled: Boolean? = null,
    val supplementNtvCxEnabled: Boolean? = null,
    val supplementAdultSwimEnabled: Boolean? = null,
    val supplementFreeTvEnabled: Boolean? = null,
    val supplementGlobalFreeTvEnabled: Boolean? = null,
    val supplementDuloCxEnabled: Boolean? = null,
    /** Optional dulo.cx Live TV Supabase JWT for `/dulo-stream/` playback (retired). */
    val supplementDuloCxAccessToken: String? = null,
    val supplementTmdbMoviesEnabled: Boolean? = null,
    val gatewayEpgEnabled: Boolean? = null,
    val externalEpgUrl: String? = null,
    val iptvOrgEpgEnabled: Boolean? = null,
    val iptvOrgEpgUrl: String? = null,
    val startOnBoot: Boolean? = null,
    val autoStartOnLaunch: Boolean? = null,
    val autoLaunchTiviMate: Boolean? = null,
)

@Serializable
data class LogoOverrideRequest(
    val channelName: String,
    val url: String,
)

@Serializable
data class EpgNameOverrideRequest(
    val channelName: String,
    val tvgId: String,
)

@Serializable
data class EpgIdOverrideRequest(
    val channelId: String,
    val tvgId: String,
)

@Serializable
data class ResolveLogoResult(
    val channelName: String,
    val tvgId: String? = null,
    val logoUrl: String? = null,
    val resolved: Boolean,
)

@Serializable
data class ResolveEpgResult(
    val channelName: String,
    val tvgId: String? = null,
    val resolved: Boolean,
)

@Serializable
data class AdminSettingsPatchResult(
    val ok: Boolean = true,
    val action: String = "patch-settings",
    val message: String = "",
    val requiresRestart: Boolean = false,
    val settings: AdminSettingsSnapshot,
)

@Serializable
data class AdminErrorResponse(
    val error: String,
    val message: String,
)

@Serializable
data class AdminImportResult(
    val ok: Boolean,
    val imported: Int = 0,
    val skipped: Int = 0,
    val errors: List<String> = emptyList(),
    val message: String = "",
)

@Serializable
data class AssetExportResult(
    val type: String,
    val layer: String,
    val count: Int,
    val entries: Map<String, String> = emptyMap(),
)

@Serializable
data class AssetImportRequest(
    val entries: Map<String, String> = emptyMap(),
    val merge: Boolean = true,
)

@Serializable
data class ResolveStreamResult(
    val channelId: String,
    val channelName: String? = null,
    val source: String,
    val playUrl: String,
    val resolved: Boolean,
    val probe: StreamProbeResult? = null,
)

@Serializable
data class StreamProbeResult(
    val ok: Boolean,
    val cached: Boolean = false,
    val bytes: Int? = null,
    val error: String? = null,
)

@Serializable
data class CategoryOverrideRequest(
    val channelId: String? = null,
    val channelName: String? = null,
    val groupTitle: String,
)

@Serializable
data class CategoryMoveRequest(
    val channelIds: List<String>,
    val groupTitle: String,
)

@Serializable
data class CategoryAuditEntry(
    val id: String,
    val name: String,
    val source: String,
    val currentGroup: String,
    val suggestedGroup: String,
    val reason: String,
)

@Serializable
data class CategoryAuditResult(
    val scanned: Int,
    val misplacements: Int,
    val entries: List<CategoryAuditEntry>,
)

@Serializable
data class AdminBackupMirror(
    val fingerprint: String,
    val label: String = "",
    val streamUrl: String = "",
    val ntvCdnLiveKey: String? = null,
    val duloChannelId: String? = null,
)

@Serializable
data class AdminBackupsResult(
    val daddyChannelId: String,
    val count: Int,
    val mirrors: List<AdminBackupMirror>,
)

@Serializable
data class AdminBackupAttachRequest(
    val daddyChannelId: String,
    val supplementId: String,
)

@Serializable
data class AdminBackupRemoveRequest(
    val daddyChannelId: String,
    val fingerprint: String,
    val deny: Boolean = true,
)

@Serializable
data class GatewayLifecycleRequest(
    val scope: String = "http",
)
