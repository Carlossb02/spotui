package com.music.spotui.data.preferences

import android.content.Context

private const val PREF_STREAM_CACHE = "StreamUrlCache"
private const val SUFFIX_URL = "_url"
private const val SUFFIX_SOURCE = "_src"
private const val SUFFIX_QUALITY = "_q"
private const val SUFFIX_TIER = "_tier"
private const val SUFFIX_EXPIRES = "_exp"
private const val SUFFIX_PROOF = "_proof"
private const val SUFFIX_PROOF_EXPIRES = "_proof_exp"
private const val SUFFIX_NETWORK = "_network"

/**
 * Returns a cached (url, source, quality) triple if the entry exists, has not
 * expired, and matches [expectedTier] (if specified). Expiry is checked against
 * the wallclock time recorded when the stream was resolved.
 */
@Synchronized
fun getCachedStream(
    context: Context,
    query: String,
    expectedTier: String? = null,
    networkHandle: Long? = null,
): Triple<String, String, String>? {
    val prefs = context.getSharedPreferences(PREF_STREAM_CACHE, Context.MODE_PRIVATE)
    val url = prefs.getString(query + SUFFIX_URL, null) ?: return null
    val source = prefs.getString(query + SUFFIX_SOURCE, "YouTube") ?: "YouTube"
    if (source == "YouTube" && networkHandle != null &&
        prefs.getLong(query + SUFFIX_NETWORK, -1L) != networkHandle) return null
    val cachedTier = prefs.getString(query + SUFFIX_TIER, null)
    if (expectedTier != null && cachedTier != expectedTier) {
        return null
    }
    val expiresAt = prefs.getLong(query + SUFFIX_EXPIRES, 0L)
    // Treat as expired 60s early to avoid edge-of-expiry failures.
    if (System.currentTimeMillis() >= expiresAt - 60_000L) {
        // Lazy cleanup — the entry is stale.
        prefs.edit()
            .remove(query + SUFFIX_URL)
            .remove(query + SUFFIX_SOURCE)
            .remove(query + SUFFIX_QUALITY)
            .remove(query + SUFFIX_TIER)
            .remove(query + SUFFIX_EXPIRES)
            .remove(query + SUFFIX_PROOF)
            .remove(query + SUFFIX_PROOF_EXPIRES)
            .remove(query + SUFFIX_NETWORK)
            .apply()
        return null
    }
    val quality = prefs.getString(query + SUFFIX_QUALITY, "") ?: ""
    return Triple(url, source, quality)
}

/** A short-lived proof for an automatic stream resolved from the same verified recording input. */
@Synchronized
internal fun getVerifiedCachedStream(
    context: Context, query: String, tier: String, fingerprint: String,
    networkHandle: Long?,
): Triple<String, String, String>? {
    val prefs = context.getSharedPreferences(PREF_STREAM_CACHE, Context.MODE_PRIVATE)
    if (prefs.getString(query + SUFFIX_PROOF, null) != fingerprint ||
        prefs.getLong(query + SUFFIX_PROOF_EXPIRES, 0L) <= System.currentTimeMillis()) return null
    return getCachedStream(context, query, tier, networkHandle)?.takeIf { it.second == "YouTube" }
}

/**
 * Persist a resolved stream URL so the next play of the same query can skip the
 * full resolution pipeline. [expiresInSeconds] is the value from the YouTube
 * player response (typically ~21600 = 6h).
 */
@Synchronized
fun setCachedStream(
    context: Context,
    query: String,
    url: String,
    source: String,
    quality: String,
    expiresInSeconds: Int,
    qualityTier: String = "",
    matchProof: String? = null,
    proofValidForMs: Long = 0L,
    networkHandle: Long? = null,
) {
    if (url.isBlank() || expiresInSeconds <= 0) return
    val expiresAt = System.currentTimeMillis() + expiresInSeconds * 1000L
    context.getSharedPreferences(PREF_STREAM_CACHE, Context.MODE_PRIVATE)
        .edit()
        .putString(query + SUFFIX_URL, url)
        .putString(query + SUFFIX_SOURCE, source)
        .putString(query + SUFFIX_QUALITY, quality)
        .putString(query + SUFFIX_TIER, qualityTier)
        .putLong(query + SUFFIX_EXPIRES, expiresAt)
        .putString(query + SUFFIX_PROOF, matchProof)
        .putLong(query + SUFFIX_PROOF_EXPIRES, minOf(expiresAt, System.currentTimeMillis() + proofValidForMs))
        .putLong(query + SUFFIX_NETWORK, networkHandle ?: -1L)
        .apply()
}

/** Remove a cached stream entry (used when the user invalidates / refreshes). */
@Synchronized
fun clearCachedStream(context: Context, query: String) {
    context.getSharedPreferences(PREF_STREAM_CACHE, Context.MODE_PRIVATE)
        .edit()
        .remove(query + SUFFIX_URL)
        .remove(query + SUFFIX_SOURCE)
        .remove(query + SUFFIX_QUALITY)
        .remove(query + SUFFIX_TIER)
        .remove(query + SUFFIX_EXPIRES)
        .remove(query + SUFFIX_PROOF)
        .remove(query + SUFFIX_PROOF_EXPIRES)
        .remove(query + SUFFIX_NETWORK)
        .apply()
}

/** Clear all cached streams completely. */
@Synchronized
fun clearAllCachedStreams(context: Context) {
    context.getSharedPreferences(PREF_STREAM_CACHE, Context.MODE_PRIVATE)
        .edit()
        .clear()
        .apply()
}


/** The same expiry timestamp used by getCachedStream, for session-memory eviction.
 * Zero means no cached entry. Never extend a signed URL's lifetime. */
fun cachedStreamExpiresAt(context: Context, query: String): Long =
    context.getSharedPreferences(PREF_STREAM_CACHE, Context.MODE_PRIVATE)
        .getLong(query + SUFFIX_EXPIRES, 0L)
