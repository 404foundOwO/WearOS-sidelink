package com.found404.sidelink.shared

import org.json.JSONArray
import org.json.JSONObject

/** What the other side told us about itself in its `hello`. */
data class PeerInfo(val proto: Int, val features: Set<String>) {
    fun supports(feature: String) = feature in features
}

/**
 * Protocol versioning. Both apps are installed by hand, so the phone and watch will often run
 * different builds. Rules:
 *  - Every side sends `hello` right after the link comes up.
 *  - A peer that never sends `hello` is a v1 peer: use only the original messages.
 *  - A feature may only be used when the peer listed it in `features`.
 *  - Unknown message types are ignored, so adding messages is always safe.
 */
object Protocol {
    /** Bump when messages change in a way old peers cannot ignore. */
    const val VERSION = 2

    const val FEATURE_ASSET_CACHE = "asset_cache"

    /** Features this build supports. */
    val FEATURES: Set<String> = setOf(FEATURE_ASSET_CACHE)

    /** Asset hashes are 16 lowercase hex chars. Validate before using one as a file name. */
    fun isValidAssetHash(h: String): Boolean =
        h.length == 16 && h.all { it in '0'..'9' || it in 'a'..'f' }

    fun hello(features: Set<String> = FEATURES): String = JSONObject().apply {
        put(CommunicationConstants.KEY_TYPE, CommunicationConstants.TYPE_HELLO)
        put(CommunicationConstants.KEY_PROTO, VERSION)
        put(CommunicationConstants.KEY_FEATURES, JSONArray(features.toList()))
    }.toString()

    fun parseHello(json: JSONObject): PeerInfo {
        val arr = json.optJSONArray(CommunicationConstants.KEY_FEATURES)
        val features = HashSet<String>()
        if (arr != null) for (i in 0 until arr.length()) features.add(arr.optString(i))
        return PeerInfo(json.optInt(CommunicationConstants.KEY_PROTO, 1), features)
    }
}
