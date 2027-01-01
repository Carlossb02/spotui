package com.music.spotui.ui.components

import com.music.spotui.data.entity.SongsModel
import kotlin.random.Random

internal fun songArtistCredits(singer: String, artistIds: String): List<Pair<String, String>> {
    val ids = artistIds.split(',').map(String::trim)
    val names = singer.split(',').map(String::trim)
    // Spotify names may contain commas. Never attach an ID to the wrong credit.
    if (ids.size == 1 && ids.first().isNotBlank() && singer.isNotBlank())
        return listOf(singer.trim() to ids.first())
    return names.mapIndexedNotNull { i, name ->
        if (name.isBlank()) null else name to if (ids.size == names.size) ids[i] else ""
    }.distinct()
}

internal const val STORY_LOOKUP_MS = 25_000L
internal const val STORY_BUFFER_MS = 10_000L
internal const val STORY_DURATION_MS = 30_000L

internal fun supportsCollectionStory(song: SongsModel): Boolean =
    song.url.isNotBlank() && !song.url.startsWith("episode:") && !song.url.startsWith("sync_pending:")

internal fun collectionStoryItems(songs: List<SongsModel>, random: Random = Random.Default): List<SongsModel> =
    songs.asSequence().filter(::supportsCollectionStory).distinctBy { it.url }.toList()
        .shuffled(random)

internal fun storyLookahead(page: Int, size: Int): List<Int> =
    if (size < 2) emptyList() else listOf(((page.toLong() + 1) % size).toInt())

// An audio source can be playable but refuse a range request in the middle.
// Only use an opening clip after both centered attempts failed to prepare.
internal fun useOpeningClip(attempt: Int, episode: Boolean, failedMedia: Boolean): Boolean =
    attempt >= 2 && !episode && failedMedia

internal fun storyStartPosition(durationMs: Long): Long =
    ((durationMs - STORY_DURATION_MS) / 2).coerceAtLeast(0L)

// Some progressive audio has no seek map. A playable opening clip is preferable to a failed story.
internal fun storyDuration(actual: Long, metadata: Long, seekable: Boolean, episode: Boolean): Long? =
    when {
        episode && (!seekable || actual <= 0) -> null
        actual > 0 -> actual
        metadata > 0 -> metadata
        else -> STORY_DURATION_MS
    }
