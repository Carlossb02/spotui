package com.music.spotui.di

import java.text.Normalizer

internal object RecordingSelectionPolicy {
    private val accents = Regex("""\p{Mn}+""")
    private val karaoke = Regex("""\b(karaoke|sing[ -]?along)\b""")
    private val noVocals = Regex("""\b(instrumental|backing track|no vocals?|without vocals?|minus one|off[ -]vocal|sin voz|sin voces|sin letra|pista de acompanamiento)\b""")
    private val vocalsOnly = Regex("""\b(a[ -]?cappella|acapella|vocals? only|solo voz|solo voces)\b""")
    private val plainExplicitSuffix = Regex("""(?:[\s(\[\-–—]+)explicit(?:\s+(?:version|audio|edition))?[\s)\]]*$""")
    private val strongerEditionLabel = Regex("""\b(uncensored|uncut|dirty (version|edit)|sin censura|not censored)\b""")
    private val ordinal = Regex(
        """(?<![\p{L}\p{N}])(?:(10|[1-9])\.?\s*[ªºao]|(primer[oa]?|segund[oa]|tercer[oa]?|cuart[oa]|quint[oa]|sext[oa]|septim[oa]|octav[oa]|noven[oa]|decim[oa]))(?![\p{L}\p{N}])""",
    )
    private val writtenOrdinals = listOf("primer", "segund", "tercer", "cuart", "quint", "sext", "septim", "octav", "noven", "decim")
    private val separators = Regex("""[^\p{L}\p{N}]+""")
    private val topicSuffix = Regex("""(?:\s*-\s*topic|\s+official|vevo)$""")

    private fun normalize(text: String): String =
        Normalizer.normalize(text.lowercase(), Normalizer.Form.NFD).replace(accents, "")

    class VocalVersions(title: String, album: String?) {
        private val target = normalize(title + " " + album.orEmpty())
        private val requestsKaraoke = karaoke.containsMatchIn(target)
        private val requestsInstrumental = noVocals.containsMatchIn(target) || requestsKaraoke
        private val requestsVocalsOnly = vocalsOnly.containsMatchIn(target)

        fun rejects(title: String, album: String?, artists: String): Boolean {
            val candidate = normalize(title + " " + album.orEmpty())
            return (!requestsKaraoke && (karaoke.containsMatchIn(candidate) || karaoke.containsMatchIn(artists.lowercase()))) ||
                (!requestsInstrumental && noVocals.containsMatchIn(candidate)) ||
                (!requestsVocalsOnly && vocalsOnly.containsMatchIn(candidate))
        }
    }

    /** The weak suffix is an uploader's claim, independent of the catalog's E badge. */
    fun weakExplicitLabel(title: String): Boolean {
        val normalized = normalize(title)
        return plainExplicitSuffix.containsMatchIn(normalized) && !strongerEditionLabel.containsMatchIn(normalized)
    }

    fun rejectsResolvedTitle(
        targetTitle: String, targetAlbum: String?, searchTitle: String, resolvedTitle: String, explicit: Boolean?,
    ): Boolean {
        return VocalVersions(targetTitle, targetAlbum).rejects(resolvedTitle, null, "") ||
            (explicit == false && !weakExplicitLabel(targetTitle) && !weakExplicitLabel(searchTitle) &&
                weakExplicitLabel(resolvedTitle))
    }

    private fun ordinalArtistKey(text: String): String? {
        val name = normalize(text.trim()).replace(topicSuffix, "")
        if (!ordinal.containsMatchIn(name)) return null
        return ordinal.replace(name) { match ->
            val number = match.groupValues[1].ifBlank {
                (writtenOrdinals.indexOfFirst { match.groupValues[2].startsWith(it) } + 1).toString()
            }
            " $number "
        }.replace(separators, " ").trim()
    }

    fun sameOrdinalArtist(left: String, right: String): Boolean =
        ordinalArtistKey(left)?.let { it == ordinalArtistKey(right) } ?: false

    data class Evidence(
        val durationDifference: Int?,
        val editionRank: Int,
        val trustedRecording: Boolean,
        val weakExplicit: Boolean,
    )

    fun shouldCheckVideo(winner: Evidence, normalTolerance: Int): Boolean =
        winner.weakExplicit || (winner.durationDifference ?: 0) > normalTolerance

    fun canReplace(winner: Evidence, alternative: Evidence, normalTolerance: Int, officialVideo: Boolean): Boolean {
        if (!alternative.trustedRecording || alternative.editionRank > winner.editionRank) return false
        if (winner.weakExplicit && !alternative.weakExplicit && alternative.durationDifference != null) return true
        return officialVideo && (winner.durationDifference ?: 0) > normalTolerance &&
            alternative.durationDifference?.let { it in 0..2 } == true
    }
}
