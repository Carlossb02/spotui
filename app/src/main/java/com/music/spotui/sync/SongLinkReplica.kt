package com.music.spotui.sync

import org.json.JSONObject

internal data class SongLinkTrack(val key: String, val title: String, val artist: String, val durationMs: Long = 0L)

internal data class SongLinkEdit(
    val videoId: String?,
    val title: String,
    val artist: String,
    val manual: Boolean,
    val at: Long,
    val actor: String,
    val durationMs: Long = 0L,
) {
    val youtubeUrl get() = videoId?.let { "https://www.youtube.com/watch?v=$it" }

    companion object {
        val videoIdPattern = Regex("[A-Za-z0-9_-]{11}")
    }
}

/** Per-installation replicas merge per track. Deletions carry a version just as writes do. */
internal data class SongLinkReplica(
    val clearedAt: Long = 0,
    val edits: Map<String, SongLinkEdit> = emptyMap(),
) {
    val lastEditAt: Long get() = maxOf(clearedAt, edits.values.maxOfOrNull { it.at } ?: 0)

    fun merge(other: SongLinkReplica): SongLinkReplica {
        val clear = maxOf(clearedAt, other.clearedAt)
        val merged = edits.filterValues { it.at > clear }.toMutableMap()
        for ((key, incoming) in other.edits) {
            if (incoming.at <= clear) continue
            val previous = merged[key]
            if (previous == null || compareValuesBy(incoming, previous, { it.at }, { it.actor }) > 0) {
                merged[key] = if (incoming.videoId != null && incoming.durationMs == 0L &&
                    previous?.videoId == incoming.videoId) incoming.copy(durationMs = previous.durationMs) else incoming
            } else if (previous.videoId != null && previous.videoId == incoming.videoId &&
                previous.durationMs == 0L && incoming.durationMs > 0L) {
                merged[key] = previous.copy(durationMs = incoming.durationMs)
            }
        }
        return SongLinkReplica(clear, merged)
    }

    fun json(): JSONObject = JSONObject().put("clear", clearedAt).put("links", JSONObject().apply {
        edits.toSortedMap().forEach { (key, edit) ->
            put(key, JSONObject().put("video", edit.videoId).put("title", edit.title)
                .put("artist", edit.artist).put("manual", edit.manual).put("at", edit.at).put("actor", edit.actor)
                .apply { if (edit.videoId != null && edit.durationMs > 0) put("ms", edit.durationMs) })
        }
    })

    companion object {
        fun parse(source: JSONObject): SongLinkReplica {
            val clear = source.optLong("clear")
            val links = source.optJSONObject("links") ?: return SongLinkReplica(clear)
            val rows = buildMap {
                for (key in links.keys()) {
                    val row = links.optJSONObject(key) ?: continue
                    val at = row.optLong("at")
                    val actor = row.optString("actor")
                    if (at <= clear || actor.isBlank() || key.isBlank()) continue
                    val video = row.optString("video").takeIf { it.isNotBlank() }
                    if (video != null && !SongLinkEdit.videoIdPattern.matches(video)) continue
                    put(key, SongLinkEdit(video, row.optString("title"), row.optString("artist"),
                        row.optBoolean("manual"), at, actor, row.optLong("ms").coerceAtLeast(0L)))
                }
            }
            return SongLinkReplica(clear, rows)
        }
    }
}
