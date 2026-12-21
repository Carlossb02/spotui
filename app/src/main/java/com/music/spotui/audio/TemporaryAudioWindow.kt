package com.music.spotui.audio

/** Only Media3 playback keys belong here, never a download path or a stream URL. */
internal class TemporaryAudioWindow {
    private var current: String? = null
    private var previous: String? = null
    private val bySong = mutableMapOf<String, String>()
    private val retired = mutableSetOf<String>()

    @Synchronized fun playing(query: String) {
        if (query != current) {
            previous = current
            current = query
        }
    }

    @Synchronized fun ended(query: String) {
        if (query == current) previous = null
    }

    @Synchronized fun stopped() {
        current = null
        previous = null
    }

    @Synchronized fun register(query: String, key: String) {
        val old = bySong.put(query, key)
        if (old != null && old != key) retired.add(old)
    }

    @Synchronized fun prune(keep: Set<String>): Set<String> {
        bySong.entries.removeAll { (query, key) ->
            val remove = query != current && query != previous && query !in keep
            if (remove) retired.add(key)
            remove
        }
        // Two different library entries may share the same recording.
        val removable = retired - bySong.values.toSet()
        retired.clear()
        return removable
    }

    @Synchronized fun keys(): Set<String> = bySong.values.toSet()
}

/** One restart per stalled position. Reset only after real progress or a new track. */
internal class BufferStallGuard {
    private var lastPosition = -1L
    private var lastBuffer = -1L
    private var since = -1L
    private var restartedAt = -1L

    fun shouldRestart(now: Long, buffering: Boolean, position: Long, buffered: Long): Boolean {
        if (restartedAt >= 0 && kotlin.math.abs(position - restartedAt) >= 2_000L) restartedAt = -1L
        if (!buffering || lastPosition != position || lastBuffer != buffered || since < 0) {
            lastPosition = position
            lastBuffer = buffered
            since = if (buffering) now else -1L
            return false
        }
        if (restartedAt >= 0 || now - since < 8_000L) return false
        restartedAt = position
        return true
    }
}
