package com.music.spotui.audio

internal object MusicRangePolicy {
    // A one-byte range or a timed-out probe is not evidence that the actual
    // playback request can read audio after the CDN refused a previous URL.
    fun confirmedOpen(status: Int, bytesRead: Int): Boolean =
        status in 200..299 && bytesRead > 0

    fun initialHeader(position: Long, length: Long, size: Long?, hasRange: Boolean): String? {
        if (position != 0L || length != -1L || hasRange) return null
        return if (size != null && size > 0) "bytes=0-" + (size - 1) else "bytes=0-"
    }

    // Only try another connection for sustained slow reads with ample playable audio.
    fun slowRead(bytes: Long, total: Long, durationMs: Long, elapsedMs: Long): Boolean {
        if (elapsedMs < 4_000 || durationMs <= 0 || bytes <= 0 || total <= bytes) return false
        val audioMs = durationMs * (bytes.toDouble() / total)
        return audioMs - elapsedMs >= 10_000 && durationMs - audioMs >= 20_000 && audioMs <= elapsedMs * 3.0
    }

    fun exactSuffix(contentRange: String?, offset: Long, size: Long): Boolean =
        contentRange?.trim()?.equals("bytes " + offset + "-" + (size - 1) + "/" + size, ignoreCase = true) == true
}
