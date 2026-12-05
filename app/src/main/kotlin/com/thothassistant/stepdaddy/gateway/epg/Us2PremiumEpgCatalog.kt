package com.thothassistant.stepdaddy.gateway.epg

import android.content.Context
import android.util.Log
import java.io.BufferedWriter
import java.io.File
import java.util.zip.GZIPOutputStream

/**
 * Gap-fills premium US cable tvg-ids (MGM+, LMN, …) from epgshare US2.
 *
 * Order: fresh runtime extract → rebuild from on-device US2 feed cache → bundled asset.
 * Host refresh of the bundled snapshot: `scripts/fetch-us2-premium-epg.py`.
 */
class Us2PremiumEpgCatalog(
    context: Context,
    private val store: EpgStore,
) {
    private val appContext = context.applicationContext
    private val runtimeFile = File(appContext.filesDir, Us2PremiumEpgConfig.RUNTIME_RELATIVE)

    fun mergeGapFill(
        writer: BufferedWriter,
        gapTvgIds: Set<String>,
        writtenChannelIds: MutableSet<String>,
        idsWithProgrammes: MutableSet<String>,
        windowStart: java.time.Instant,
        windowEnd: java.time.Instant,
        channelCountRef: (Int) -> Unit,
        programmeCountRef: (Int) -> Unit,
        getChannelCount: () -> Int,
        getProgrammeCount: () -> Int,
    ): Int {
        val wanted = gapTvgIds.filter { it in Us2PremiumEpgConfig.PREMIUM_PLAYLIST_IDS }.toSet()
        if (wanted.isEmpty()) return 0
        val extract = resolveExtractFile(wanted) ?: return 0
        val before = getProgrammeCount()
        mergeExtract(
            writer = writer,
            extract = extract,
            wanted = wanted,
            writtenChannelIds = writtenChannelIds,
            idsWithProgrammes = idsWithProgrammes,
            windowStart = windowStart,
            windowEnd = windowEnd,
            channelCountRef = channelCountRef,
            programmeCountRef = programmeCountRef,
            getChannelCount = getChannelCount,
            getProgrammeCount = getProgrammeCount,
        )
        val added = getProgrammeCount() - before
        if (added > 0) {
            Log.i(TAG, "US2 premium extract: +$added programmes for ${wanted.size} ids")
        }
        return added
    }

    fun resolveExtractFile(wanted: Set<String>): File? {
        if (runtimeFile.isFile && runtimeFile.length() > 0L && extractCovers(runtimeFile, wanted)) {
            return runtimeFile
        }
        val us2Cache = store.feedCacheFile(Us2PremiumEpgConfig.US2_FEED_URL)
        if (us2Cache.isFile && us2Cache.length() > 0L) {
            runCatching { rebuildFromUs2Cache(us2Cache, wanted) }
                .onSuccess { if (runtimeFile.isFile && runtimeFile.length() > 0L) return runtimeFile }
                .onFailure { Log.w(TAG, "US2 premium extract rebuild failed: ${it.message}") }
        }
        return copyBundledExtract()?.takeIf { it.isFile && it.length() > 0L }
    }

    private fun extractCovers(file: File, wanted: Set<String>): Boolean {
        if (wanted.isEmpty()) return true
        val found = linkedSetOf<String>()
        XmltvParser.iterBlocksFromGzip(file, "programme", "programme", "channel", wanted).forEach { block ->
            XmltvParser.blockAttrValue(block, "channel")?.let { found += it }
            if (found.containsAll(wanted)) return true
        }
        // Partial cover (e.g. MGM+ only while LMN is still wanted) must rebuild.
        return found.containsAll(wanted)
    }

    private fun rebuildFromUs2Cache(us2Cache: File, wanted: Set<String>) {
        runtimeFile.parentFile?.mkdirs()
        val tmp = File(runtimeFile.parentFile, "${runtimeFile.name}.part")
        GZIPOutputStream(tmp.outputStream()).bufferedWriter(Charsets.UTF_8).use { out ->
            out.write("""<?xml version="1.0" encoding="UTF-8"?>""")
            out.write("\n<tv generator-info-name=\"StepDaddy US2 premium extract\">")
            val writtenChannels = linkedSetOf<String>()
            XmltvParser.iterBlocksFromGzip(us2Cache, "channel", "channel", "id", wanted).forEach { block ->
                val id = XmltvParser.blockAttrValue(block, "id") ?: return@forEach
                if (id !in wanted || !writtenChannels.add(id)) return@forEach
                out.write("\n")
                out.write(block.trim())
            }
            wanted.forEach { id ->
                if (writtenChannels.add(id)) {
                    out.write("\n<channel id=\"${xmlEscape(id)}\"><display-name>${xmlEscape(id)}</display-name></channel>")
                }
            }
            XmltvParser.iterBlocksFromGzip(us2Cache, "programme", "programme", "channel", wanted).forEach { block ->
                out.write("\n")
                out.write(block.trim())
            }
            out.write("\n</tv>")
        }
        if (!tmp.renameTo(runtimeFile)) {
            runtimeFile.writeBytes(tmp.readBytes())
            tmp.delete()
        }
        Log.i(TAG, "US2 premium extract rebuilt from feed cache (${runtimeFile.length()} bytes)")
    }

    private fun copyBundledExtract(): File? {
        runtimeFile.parentFile?.mkdirs()
        return runCatching {
            appContext.assets.open(Us2PremiumEpgConfig.BUNDLED_ASSET).use { input ->
                runtimeFile.outputStream().use { output -> input.copyTo(output) }
            }
            runtimeFile
        }.onFailure {
            Log.w(TAG, "bundled US2 premium extract missing: ${it.message}")
        }.getOrNull()
    }

    private fun mergeExtract(
        writer: BufferedWriter,
        extract: File,
        wanted: Set<String>,
        writtenChannelIds: MutableSet<String>,
        idsWithProgrammes: MutableSet<String>,
        windowStart: java.time.Instant,
        windowEnd: java.time.Instant,
        channelCountRef: (Int) -> Unit,
        programmeCountRef: (Int) -> Unit,
        getChannelCount: () -> Int,
        getProgrammeCount: () -> Int,
    ) {
        var channelCount = getChannelCount()
        var programmeCount = getProgrammeCount()
        XmltvParser.iterBlocksFromGzip(extract, "channel", "channel", "id", wanted).forEach { block ->
            val id = XmltvParser.blockAttrValue(block, "id") ?: return@forEach
            if (id !in wanted || !writtenChannelIds.add(id)) return@forEach
            writer.write("\n")
            writer.write(block.trim())
            channelCount++
        }
        XmltvParser.iterBlocksFromGzip(extract, "programme", "programme", "channel", wanted).forEach { block ->
            val id = XmltvParser.blockAttrValue(block, "channel") ?: return@forEach
            if (id !in wanted) return@forEach
            if (!XmltvParser.programmeInWindow(block, windowStart, windowEnd)) return@forEach
            writer.write("\n")
            writer.write(block.trim())
            programmeCount++
            idsWithProgrammes += id
        }
        channelCountRef(channelCount)
        programmeCountRef(programmeCount)
    }

    companion object {
        private const val TAG = "Us2PremiumEpg"

        private fun xmlEscape(value: String): String =
            value.replace("&", "&amp;").replace("<", "&lt;").replace("\"", "&quot;")
    }
}
