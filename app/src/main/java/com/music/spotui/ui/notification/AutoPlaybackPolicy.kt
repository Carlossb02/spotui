package com.music.spotui.ui.notification

import com.music.spotui.data.entity.SongsModel

// The current item and queue are persisted separately. Never apply the position
// of a saved episode to a different item if the queue snapshot is older.
internal fun resumeQueue(saved: SongsModel, queue: List<SongsModel>, cursor: Int): Pair<List<SongsModel>, Int> {
    val index = cursor.takeIf { queue.getOrNull(it)?.url == saved.url }
        ?: queue.indexOfFirst { it.url == saved.url }
    return if (index >= 0) queue to index else (listOf(saved) + queue) to 0
}

// Auto can retain a browse ID across process death. Never substitute the song
// now occupying its old position if the playlist has since been reordered.
internal fun restoredBrowseIndex(ids: List<Int>, index: Int, id: Int): Int? {
    if (ids.getOrNull(index) == id) return index
    return ids.indices.singleOrNull { ids[it] == id }
}

internal fun autoResumePoint(saved: Pair<SongsModel, Long>?, queue: List<SongsModel>, cursor: Int): Pair<SongsModel, Long>? =
    saved ?: queue.getOrNull(cursor)?.let { it to 0L }

// A failed source must not hide the rest of the car's home screen.
internal suspend fun <T> carSection(onFailure: (Exception) -> Unit, load: suspend () -> List<T>): List<T> =
    try {
        load()
    } catch (cancelled: kotlinx.coroutines.CancellationException) {
        throw cancelled
    } catch (failure: Exception) {
        onFailure(failure)
        emptyList()
    }
