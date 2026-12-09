package com.music.spotui.di

import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope

/** Catalogue and video lookups can overlap. Only the identity ranking decides the result. */
internal object RecordingSearch {
    enum class Shelf { SONGS, VIDEOS }

    suspend fun find(
        seed: String,
        useVideo: Boolean,
        fullSearch: Boolean,
        excluded: Set<String>,
        hint: RecordingMatcher.Track? = null,
        loadTrack: suspend () -> RecordingMatcher.Track,
        search: suspend (String, Shelf) -> List<RecordingMatcher.Candidate>,
        onProvisional: ((String) -> Unit)? = null,
        includeOfficialAudioVideos: Boolean = false,
    ): List<RecordingMatcher.Match> = coroutineScope {
        val metadata = async { loadTrack() }
        fun titleAndArtist(track: RecordingMatcher.Track) =
            "${track.title} ${track.artist.replace(",", "")}".trim()
        fun withAlbum(track: RecordingMatcher.Track): String {
            val album = track.album?.trim().orEmpty()
            val title = titleAndArtist(track)
            return if (album.isBlank() || album.equals(track.title, ignoreCase = true)) title else "$title $album"
        }
        suspend fun discoveryTarget() = hint?.takeIf { it.title.isNotBlank() && it.artist.isNotBlank() }
            ?: metadata.await()

        val firstSongs = async { search(seed, Shelf.SONGS) }
        val releaseAudio = async { search("${titleAndArtist(discoveryTarget())} official audio", Shelf.SONGS) }
        val releaseVideos = if (useVideo) async { search(withAlbum(discoveryTarget()), Shelf.VIDEOS) } else null
        try {
            val initial = firstSongs.await()
            if (!fullSearch && onProvisional != null && !metadata.isCompleted && hint != null) {
                RecordingMatcher.rank(hint, initial.filterNot { it.id in excluded }).firstOrNull()
                    ?.takeIf { it.exact }?.candidate?.id?.let(onProvisional)
            }
            val track = metadata.await()
            fun rank(candidates: List<RecordingMatcher.Candidate>, allowFeaturedCredits: Boolean = false) =
                RecordingMatcher.rank(track, candidates.filterNot { it.id in excluded }, allowFeaturedCredits)

            val initialMatches = rank(initial)
            val leading = initialMatches.firstOrNull()
            if (!fullSearch && leading?.exact == true) return@coroutineScope initialMatches

            leading?.takeIf { it.hasCloseEvidence() }?.candidate?.id?.let { onProvisional?.invoke(it) }
            val releases = initial + releaseAudio.await() + releaseVideos?.await().orEmpty()
            val matches = rank(releases)
            val best = matches.firstOrNull()
            if (!fullSearch && best?.hasCloseEvidence() == true) return@coroutineScope matches

            best?.candidate?.id?.let { onProvisional?.invoke(it) }
            val albumSearch = withAlbum(track).takeUnless { it.equals(seed, ignoreCase = true) || it.isBlank() }
                ?.let { phrase -> async { search(phrase, Shelf.SONGS) } }
            val videoSearch = if (useVideo) {
                val query = "${titleAndArtist(track)} official video"
                if (query.equals(seed, ignoreCase = true)) null else async { search(query, Shelf.VIDEOS) }
            } else null

            val audioVideos = if (includeOfficialAudioVideos && useVideo) async {
                search("${titleAndArtist(track)} official audio", Shelf.VIDEOS)
            } else null
            val candidates = releases + albumSearch?.await().orEmpty() +
                videoSearch?.await().orEmpty() + audioVideos?.await().orEmpty()
            val ranked = rank(candidates).ifEmpty { rank(candidates, allowFeaturedCredits = true) }
            if (ranked.isNotEmpty()) return@coroutineScope ranked

            // Repeat discovery without the album, edition suffix, or artist-first
            // ordering. The same authoritative recording checks still apply.
            val plain = titleAndArtist(track)
            if (plain.isBlank()) return@coroutineScope emptyList()
            val songs = plain.takeUnless { it.equals(seed, ignoreCase = true) ||
                albumSearch != null && it.equals(withAlbum(track), ignoreCase = true) }
                ?.let { phrase -> async { search(phrase, Shelf.SONGS) } }
            val videos = plain.takeIf { useVideo && !it.equals(withAlbum(discoveryTarget()), ignoreCase = true) }
                ?.let { phrase -> async { search(phrase, Shelf.VIDEOS) } }
            val retried = songs?.await().orEmpty() + videos?.await().orEmpty()
            rank(retried).ifEmpty { rank(retried, allowFeaturedCredits = true) }
        } finally {
            releaseAudio.cancel()
            releaseVideos?.cancel()
        }
    }

    private fun RecordingMatcher.Match.hasCloseEvidence() =
        durationDifference?.let { it <= 2 } == true && evidence <= 3 && edition != ContentEditionPolicy.UNKNOWN
}
