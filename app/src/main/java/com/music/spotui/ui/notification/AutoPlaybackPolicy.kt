package com.music.spotui.ui.notification

import com.music.spotui.data.entity.SongsModel

// The current item and queue are persisted separately. Never apply the position
// of a saved episode to a different item if the queue snapshot is older.
internal fun resumeQueue(saved: SongsModel, queue: List<SongsModel>, cursor: Int): Pair<List<SongsModel>, Int> {
    val index = cursor.takeIf { queue.getOrNull(it)?.url == saved.url }
        ?: queue.indexOfFirst { it.url == saved.url }
    return if (index >= 0) queue to index else (listOf(saved) + queue) to 0
}
