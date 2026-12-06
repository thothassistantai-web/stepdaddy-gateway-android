package com.thothassistant.stepdaddy.gateway.upstream

/** Unknown / malformed DaddyLive channel id. Routes answer 404; never counts against a mirror. */
class ChannelNotFoundException(channelId: String) :
    IllegalArgumentException("channel_not_found: ${channelId.take(32)}")

/**
 * Rejects ids before any mirror/hub fetch (e.g. "00", "999999", "", "abc").
 * DaddyLive ids are positive decimal integers without leading zeros.
 */
object ChannelIdValidator {
    private const val MAX_ID_DIGITS = 6

    fun isWellFormed(channelId: String): Boolean {
        val id = channelId.trim()
        if (id.isEmpty() || id.length > MAX_ID_DIGITS) return false
        if (!id.all { it in '0'..'9' }) return false
        if (id[0] == '0') return false
        return true
    }

    /**
     * @param knownIds current channel catalog ids; when empty (cold boot, no disk cache)
     *   only the well-formed check applies.
     * @param allowUnlisted event `tv|<id>` mirrors may reference ids outside the 24/7 list.
     */
    fun isAcceptable(channelId: String, knownIds: Set<String>, allowUnlisted: Boolean = false): Boolean {
        if (!isWellFormed(channelId)) return false
        if (allowUnlisted || knownIds.isEmpty()) return true
        return channelId.trim() in knownIds
    }

    fun requireAcceptable(channelId: String, knownIds: Set<String>, allowUnlisted: Boolean = false) {
        if (!isAcceptable(channelId, knownIds, allowUnlisted)) throw ChannelNotFoundException(channelId)
    }
}
