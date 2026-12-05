package com.thothassistant.stepdaddy.gateway.epg

import android.content.Context
import android.util.Log
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import org.json.JSONObject
import java.io.File
import java.util.Locale

@Serializable
private data class MappingAsset(
    val mapping: Map<String, String> = emptyMap(),
    val mapped_count: Int = 0,
)

/**
 * Maps DaddyLive channel ids / display names to playlist [tvg-id] values.
 * Load order: bundled id map → runtime id map → research mappings → bundled name overrides → runtime name overrides.
 */
class EpgChannelMapper(context: Context) {
  private val appContext = context.applicationContext
  private val json = Json { ignoreUnknownKeys = true }
  private val researchStore = DaddyliveEpgResearchStore(appContext)
  private val byChannelId: MutableMap<String, String> = mutableMapOf()
  private val byNormName: MutableMap<String, String> = mutableMapOf()

  /** True when stale runtime id mappings were corrected (triggers one-time EPG rebuild). */
  val mappingMigrationApplied: Boolean

  init {
    loadBundledIdMap(appContext)
    mappingMigrationApplied = loadRuntimeIdMap(appContext)
    applyAuthoritativeIdCorrections()
    loadBundledNameOverrides(appContext)
    loadRuntimeNameOverrides(appContext)
  }

  fun tvgIdFor(channelId: String, channelName: String): String? {
    byChannelId[channelId.trim()]?.let { return it }
    researchStore.lookupByChannelId(channelId)?.tvgId?.let { return it }
    researchStore.lookupByName(channelName)?.tvgId?.let { return it }
    return tvgIdForName(channelName)
  }

  /** Name-only lookup (supplements, runtime overrides, research). */
  fun tvgIdForName(channelName: String): String? {
    researchStore.lookupByName(channelName)?.tvgId?.let { return it }
    lookupNameOverride(channelName)?.let { return it }
    for (variant in nameLookupVariants(channelName)) {
      if (variant == channelName) continue
      researchStore.lookupByName(variant)?.tvgId?.let { return it }
      lookupNameOverride(variant)?.let { return it }
    }
    return null
  }

  private fun lookupNameOverride(channelName: String): String? {
    val norm = normalizeName(channelName)
    if (norm.isEmpty()) return null
    return byNormName[norm]
  }

  private fun nameLookupVariants(channelName: String): List<String> {
    val trimmed = channelName.trim()
    if (trimmed.isEmpty()) return emptyList()
    val variants = linkedSetOf(trimmed)
    val stripped = trimmed.replace(
        Regex("\\s+(CDN|Falcon|Mena)\\s*$", RegexOption.IGNORE_CASE),
        "",
    ).trim()
    if (stripped.isNotEmpty()) variants += stripped
    val noFlag = trimmed.replace(Regex("[🇺🇸🇬🇧🇨🇦📡🎬]"), "").trim()
    if (noFlag.isNotEmpty()) variants += noFlag
    return variants.toList()
  }

  fun mappedCount(): Int = byChannelId.size + byNormName.size

  fun nameOverrideCount(): Int = byNormName.size

  fun allTvgIds(channelIds: Collection<String>, namesById: Map<String, String>): Set<String> {
    val out = linkedSetOf<String>()
    channelIds.forEach { id ->
      val name = namesById[id].orEmpty()
      tvgIdFor(id, name)?.let { out += it }
    }
    return out
  }

  fun putRuntimeNameOverride(channelName: String, tvgId: String) {
    val name = channelName.trim()
    val id = tvgId.trim()
    if (name.isEmpty() || id.isEmpty()) return
    synchronized(byNormName) {
      byNormName[normalizeName(name)] = id
    }
  }

  fun putRuntimeIdOverride(channelId: String, tvgId: String) {
    val key = channelId.trim()
    val value = tvgId.trim()
    if (key.isEmpty() || value.isEmpty()) return
    synchronized(byChannelId) {
      byChannelId[key] = value
    }
  }

  fun saveRuntimeNameOverrides(context: Context) {
    val file = runtimeNameOverridesFile(context)
    file.parentFile?.mkdirs()
    val bundled = loadBundledNameOverrideKeys(context)
    val snapshot = synchronized(byNormName) { byNormName.toMap() }
    val runtimeOnly = snapshot.filter { (norm, tvg) -> bundled[norm] != tvg }
    val jsonOut = JSONObject()
    runtimeOnly.forEach { (norm, tvg) -> jsonOut.put(norm, tvg) }
    file.writeText(jsonOut.toString())
    Log.i(TAG, "Saved ${runtimeOnly.size} runtime EPG name overrides")
  }

  fun saveRuntimeIdMap(context: Context) {
    val file = File(context.filesDir, "epg/channel_epg_map.json")
    file.parentFile?.mkdirs()
    val snapshot = synchronized(byChannelId) { byChannelId.toMap() }
    val asset = MappingAsset(mapping = snapshot, mapped_count = snapshot.size)
    file.writeText(json.encodeToString(asset))
    Log.i(TAG, "Saved ${snapshot.size} runtime EPG id mappings")
  }

  private fun loadBundledIdMap(context: Context) {
    try {
      val text = context.assets.open(EpgConfig.MAPPING_ASSET).bufferedReader().use { it.readText() }
      val asset = json.decodeFromString<MappingAsset>(text)
      asset.mapping.forEach { (id, tvg) -> putIdMapping(id, tvg) }
    } catch (_: Exception) {
      // Asset missing — name overrides may still apply.
    }
  }

  private fun loadRuntimeIdMap(context: Context): Boolean {
    val file = File(context.filesDir, "epg/channel_epg_map.json")
    if (!file.isFile) return false
    var dirty = false
    runCatching {
      val asset = json.decodeFromString<MappingAsset>(file.readText())
      asset.mapping.forEach { (id, tvg) ->
        val corrected = correctStaleRuntimeId(id, tvg)
        if (corrected != tvg) dirty = true
        putIdMapping(id, corrected)
      }
    }
    if (dirty) {
      saveRuntimeIdMap(context)
      Log.i(TAG, "Corrected stale runtime EPG id mappings")
    }
    return dirty
  }

  private fun applyAuthoritativeIdCorrections() {
    AUTHORITATIVE_ID_MAPPINGS.forEach { (id, tvg) ->
      byChannelId[id] = tvg
    }
  }

  private fun correctStaleRuntimeId(channelId: String, tvgId: String): String {
    val stale = STALE_RUNTIME_ID_VALUES[channelId] ?: return tvgId
    return if (tvgId in stale) AUTHORITATIVE_ID_MAPPINGS[channelId] ?: tvgId else tvgId
  }

  private fun loadBundledNameOverrides(context: Context) {
    runCatching {
      val text = context.assets.open(EpgConfig.NAME_OVERRIDES_ASSET).bufferedReader().use { it.readText() }
      val root = JSONObject(text)
      root.keys().forEach { key ->
        val tvg = root.optString(key).trim()
        if (tvg.isNotEmpty()) {
          putNameOverride(key, tvg)
        }
      }
      Log.i(TAG, "Loaded ${root.length()} bundled EPG name overrides")
    }.onFailure {
      Log.w(TAG, "Bundled EPG name overrides missing or invalid")
    }
  }

  private fun loadRuntimeNameOverrides(context: Context) {
    val file = runtimeNameOverridesFile(context)
    if (!file.isFile) return
    runCatching {
      val root = JSONObject(file.readText())
      root.keys().forEach { key ->
        val tvg = root.optString(key).trim()
        if (tvg.isNotEmpty()) {
          byNormName[key.trim()] = tvg
        }
      }
      Log.i(TAG, "Loaded ${root.length()} runtime EPG name overrides")
    }.onFailure { exc ->
      Log.w(TAG, "Runtime EPG name overrides load failed", exc)
    }
  }

  private fun loadBundledNameOverrideKeys(context: Context): Map<String, String> {
    return runCatching {
      val text = context.assets.open(EpgConfig.NAME_OVERRIDES_ASSET).bufferedReader().use { it.readText() }
      val root = JSONObject(text)
      buildMap {
        root.keys().forEach { key ->
          val tvg = root.optString(key).trim()
          if (tvg.isNotEmpty()) put(normalizeName(key), tvg)
        }
      }
    }.getOrDefault(emptyMap())
  }

  private fun putIdMapping(channelId: String, tvgId: String) {
    val key = channelId.trim()
    val value = tvgId.trim()
    if (key.isNotEmpty() && value.isNotEmpty()) {
      byChannelId[key] = value
    }
  }

  private fun putNameOverride(displayName: String, tvgId: String) {
    val norm = normalizeName(displayName)
    if (norm.isNotEmpty()) {
      byNormName[norm] = tvgId.trim()
    }
  }

  companion object {
    private const val TAG = "EpgChannelMapper"
    const val RUNTIME_NAME_OVERRIDES_FILE = "epg/name_overrides.json"

    /** Bundled truth for channels that had bad auto-mappings in older builds. */
    private val AUTHORITATIVE_ID_MAPPINGS = mapOf(
        "326" to "LifetimeNetwork.us",
        // iptv-org LifetimeMovieNetwork.us is stub-only; epgshare LMN.HD.us2 has real titles.
        "389" to "LMN.HD.us2",
        "689" to "HBO2.us",
        // DaddyLive 791 (MGM+ / Epix) — iptv-org MGMPlus.us has stub-only guide;
        // epgshare US2 id carries real titles (e.g. The Preacher's Wife).
        "791" to "MGM+.HD.us2",
        // Bulk Live-programming / empty iptv-org .us stubs → epgshare US2 denser ids.
        "51" to "ABC.National.Feed.us2",
        "53" to "NBC.East.Stream.us2",
        "66" to "TUDN.us2",
        "131" to "Telemundo.Satellite.Feed.us2",
        "132" to "Univision.Network.HD.us2",
        "210" to "PBS.Stream.us2",
        "280" to "CW.us2",
        "282" to "Heroes.and.Icons.Network.SD.us2",
        "293" to "ReelzChannel.HD.us2",
        "296" to "Hallmark.Mystery.HD.us2",
        "323" to "HLN.HD.us2",
        "325" to "ION.Television.HD.us2",
        "333" to "Paramount+.with.Showtime.HD.us2",
        "382" to "Home.and.Garden.Television.HD.us2",
        "603" to "Smithsonian.HD.Network.us2",
        "644" to "Turner.Classic.Movies.HD.us2",
        "646" to "RACER.Network.HD.us2",
        "655" to "WE.tv.HD.us2",
        "669" to "Crime.and.Investigation.Network.HD.us2",
        "751" to "Family.Entertainment.Television.us2",
        "759" to "SNY.SportsNet.New.York.HD.us2",
        "764" to "Spectrum.SportsNet.LA.Dodgers.HD.us2",
        "766" to "WABC-DT.us_locals1",
        "277" to "WCAU-DT.us_locals1",
        "695" to "Sky.News.HD.uk",
        "829" to "MASN.-.Mid.Atlantic.Sports.Network.us2",
        "845" to "UNIVERSO.HD.us2",
        "974" to "Starz.Kids.HD.us2",
        "982" to "Spectrum.SportsNet.Lakers.HD.us2",
        "151" to "beINSportsMax7.qa",
        "597" to "beINSportsMax8.qa",
    )

    private val STALE_RUNTIME_ID_VALUES = mapOf(
        "326" to setOf("USANetwork.us", "USA.Network.HD.us2", "USA.Network.HD.(Pacific).us2"),
        "389" to setOf("LifetimeNetwork.us", "LifetimeMovieNetwork.us"),
        "689" to setOf("HBO2.HD.(Pacific).us2", "HBO2.ca", "HBO2.HD.us2"),
        "791" to setOf("MGMPlus.us"),
        "51" to setOf("ABC.us"),
        "53" to setOf("NBC.us"),
        "66" to setOf("TUDN.us"),
        "131" to setOf("Telemundo.us"),
        "132" to setOf("Univision.us"),
        "210" to setOf("PBS.us"),
        "277" to setOf("NBCSportsPhiladelphiaPlus.us"),
        "280" to setOf("WBNGTV122.us"),
        "282" to setOf("HeroesIcons.us"),
        "293" to setOf("Reelz.us"),
        "296" to setOf("HallmarkMoviesMysteries.us"),
        "323" to setOf("WGENTV82.us"),
        "325" to setOf("WZRB471.us"),
        "333" to setOf("Showtime.us"),
        "382" to setOf("HGTV.us"),
        "603" to setOf("SmithsonianChannel.us"),
        "644" to setOf("TCM.us"),
        "646" to setOf("RacerNetwork.us"),
        "655" to setOf("WhitewaterEducationTelevision.us"),
        "669" to setOf("CrimePlusInvestigation.us"),
        "695" to setOf("Showtime.us"),
        "751" to setOf("FamilyEntertainmentTV.us"),
        "759" to setOf("SportsNetNewYork.us"),
        "764" to setOf("SpectrumSportsNetLA.us"),
        "766" to setOf("WWHO61.us"),
        "829" to setOf("MASN.us"),
        "845" to setOf("NBCUniverso.us"),
        "974" to setOf("StarzKidsFamily.us"),
        "982" to setOf("SpectrumSportsNet.us"),
        "151" to setOf("Canal13LaRioja.ar"),
        "597" to setOf("Canal13LaRioja.ar"),
    )

    fun runtimeNameOverridesFile(context: Context): File =
        File(context.filesDir, RUNTIME_NAME_OVERRIDES_FILE)

    fun normalizeName(name: String): String {
      var s = name.lowercase(Locale.US)
      s = s.replace(Regex("\\([^)]*\\)"), " ")
      s = s.replace("+", " plus ").replace("&", " and ")
      s = s.replace(Regex("\\b(usa|us|uk|hd|fhd|4k|sd|tv|channel|live)\\b"), " ")
      s = s.replace(Regex("[^a-z0-9]+"), " ")
      return s.trim().replace(Regex("\\s+"), " ")
    }
  }
}
