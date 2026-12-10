package com.music.spotui.di

import java.text.Normalizer

internal object RecordingSelectionPolicy {
    private val accents = Regex("""\p{Mn}+""")
    private val karaoke = Regex("""\b(karaoke|sing[ -]?along)\b""")
    private val noVocals = Regex("""\b(instrumental|backing track|no vocals?|without vocals?|minus one|off[ -]vocal|sin voz|sin voces|sin letra|pista de acompanamiento)\b""")
    private val vocalsOnly = Regex("""\b(a[ -]?cappella|acapella|vocals? only|solo voz|solo voces)\b""")
    private val plainExplicitSuffix = Regex("""(?:[\s(\[\-–—]+)explicit(?:\s+(?:version|audio|edition))?[\s)\]]*$""")
    private val extendedEdition = Regex(
        """\b(?:extended|extented|entended)\s+(?:club\s+)?(?:mix|remix|version|edit|cut)\b|\b(?:version\s+extendida|mezcla\s+extendida|mix\s+extendido)\b|(?:[(\[\-–—])\s*extended\s*(?:[)\]]|$)""",
    )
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

    class MixLength(title: String, album: String?) {
        private val wantsExtended = hasExtendedEdition(title, album)

        fun rejects(title: String, album: String?): Boolean =
            !wantsExtended && hasExtendedEdition(title, album)
    }

    private fun hasExtendedEdition(title: String, album: String?): Boolean =
        extendedEdition.containsMatchIn(normalize(title)) ||
            album?.let { extendedEdition.containsMatchIn(normalize(it)) } == true

    // In the last-resort pass, two exact performers can corroborate an official
    // release even when one catalogue credits a different distributor or artist name.
    fun corroboratedCredits(expected: Int, matched: Int, credited: Int): Boolean =
        expected >= 3 && matched >= 2 && matched == expected - 1 && credited in matched..expected

    fun rejectsResolvedTitle(
        targetTitle: String, targetAlbum: String?, searchTitle: String, resolvedTitle: String, explicit: Boolean?,
    ): Boolean {
        return VocalVersions(targetTitle, targetAlbum).rejects(resolvedTitle, null, "") ||
            MixLength(targetTitle, targetAlbum).rejects(resolvedTitle, null) ||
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

    private fun durationToleranceMs(referenceMs: Long): Long =
        (referenceMs / 50).coerceIn(4_000L, 6_000L)

    fun hasExtraAudio(referenceMs: Long?, actualMs: Long?): Boolean =
        referenceMs != null && referenceMs > 0 && actualMs != null &&
            actualMs - referenceMs > durationToleranceMs(referenceMs)

    fun matchesAudioDuration(referenceMs: Long, actualMs: Long?): Boolean =
        referenceMs > 0 && actualMs != null && actualMs > 0 &&
            kotlin.math.abs(actualMs - referenceMs) <= durationToleranceMs(referenceMs)

    fun corroboratesDurationAlternative(
        exactCreditsAndTitle: Boolean, sameEdition: Boolean, unknownDecoration: Boolean,
        durationDifferenceSeconds: Int?,
    ): Boolean = exactCreditsAndTitle && sameEdition && !unknownDecoration &&
        durationDifferenceSeconds?.let { it in 0..2 } == true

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
