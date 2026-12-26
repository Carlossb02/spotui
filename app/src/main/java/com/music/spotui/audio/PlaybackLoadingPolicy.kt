package com.music.spotui.audio

internal object PlaybackLoadingPolicy {
    // Never project an outgoing decoder's clock onto newly selected artwork.
    fun displayPosition(visible: String, requested: String, loaded: String?, resolving: Boolean,
                        engine: Long, pending: Long?): Long = when {
        pending != null -> pending
        visible.isBlank() || visible != requested || visible != loaded || resolving -> 0L
        else -> engine
    }.coerceAtLeast(0L)

    fun deferBackgroundWork(playWhenReady: Boolean, resolving: Boolean, buffering: Boolean) =
        playWhenReady && (resolving || buffering)
    fun preparingSameEpisode(query: String, videoId: String, preparing: Boolean) =
        preparing && (query == "yt_ep:$videoId" || query.startsWith("yt_ep:$videoId|"))
    fun canPreload(resolving: Boolean, hasMedia: Boolean, ready: Boolean): Boolean =
        !resolving && (!hasMedia || ready)

    // Once the last byte is buffered even a short track can safely yield the network.
    fun lowReserve(position: Long, buffered: Long, duration: Long): Boolean =
        buffered - position < 12_000L && !(duration > 0 && buffered >= duration - 500L)

    fun renewImmediately(music: Boolean, host: String?, code: Int?) =
        music && host?.endsWith(".googlevideo.com", ignoreCase = true) == true &&
            code in listOf(401, 403, 404, 410)

    // A previous player's END can still be queued after the selection has changed.
    fun ownsEnd(observed: Long, current: Long, loaded: String?, requested: String,
                visible: String, wantsAudio: Boolean, resolving: Boolean, ended: Boolean): Boolean =
        observed == current && wantsAudio && !resolving && ended &&
            requested.isNotBlank() && loaded == requested && visible == requested

    fun prematureMusicEnd(positionMs: Long, durationMs: Long): Boolean =
        positionMs >= 0L && (if (durationMs > 0) durationMs - positionMs > 2_000L else positionMs == 0L)

    fun retrySameSource(attempt: Int, position: Long, networkAudio: Boolean, http: Int?, errorCode: Int): Boolean =
        attempt == 0 && position >= 0 && networkAudio &&
            if (http != null) http == 408 || http in 500..599
            else errorCode in 2000..2002 || errorCode == 1003

    fun exactCandidate(
        stage: Int, artistExact: Boolean, titleExact: Boolean, recordingExact: Boolean,
        albumExact: Boolean, albumVersionExact: Boolean, explicitExact: Boolean,
        durationDifference: Int?, official: Boolean, userUpload: Boolean,
    ): Boolean = stage == 1 && artistExact && titleExact && recordingExact && albumExact &&
        albumVersionExact && explicitExact && durationDifference != null && durationDifference in 0..2 &&
        official && !userUpload
}
