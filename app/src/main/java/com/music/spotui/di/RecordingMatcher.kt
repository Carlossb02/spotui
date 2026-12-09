package com.music.spotui.di

import java.text.Normalizer
import java.util.Locale
import kotlin.math.abs

/** Selects by recording identity. Search rank is used only to break ties in the available evidence. */
internal object RecordingMatcher {
    enum class Source { CATALOGUE, OFFICIAL_VIDEO, OTHER }
    enum class Version {
        EXTENDED, EDIT, REMIX, LIVE, ACOUSTIC, KARAOKE, INSTRUMENTAL, VOCALS_ONLY,
        FASTER, SLOWER, EFFECT, COVER, DEMO, REMASTER, MONO, LANGUAGE,
    }

    data class Track(
        val title: String, val artist: String, val album: String?, val duration: Int?, val explicit: Boolean?,
    )

    data class Candidate(
        val id: String, val title: String, val artists: List<String>, val album: String?,
        val duration: Int?, val explicit: Boolean, val source: Source,
    )

    data class Match(
        val candidate: Candidate,
        val versions: Set<Version>,
        val matchingArtists: Int,
        val durationDifference: Int?,
        val albumMatches: Boolean,
        val exact: Boolean,
        val evidence: Int,
        val edition: Int,
        val literalTitle: Boolean,
    )

    private data class Name(val title: String, val versions: Set<Version>, val detail: String, val original: String)
    private val marks = Regex("""\p{M}+""")
    private val punctuation = Regex("""[^\p{L}\p{N}]+""")
    private val brackets = Regex("""\(([^()]*)\)|\[([^\[\]]*)]""")
    private val delimiter = Regex("""\s+[-–—|]\s+""")
    private val performers = Regex("""\s*[,;&]\s*|\s+(?:and|feat\.?|ft\.?|featuring|x|y)\s+""")
    private val feature = Regex("""(?:^|\s)(?:feat|featuring|ft)\.?\s+.+$""")
    private val featuringDecoration = Regex("""(?:feat|featuring|ft|with|con)\s+.+""")
    private val featuredArtistCredit = Regex("""^(?:feat|featuring|ft|with|con)\.?\s+(.+)$""")
    private val channelSuffix = Regex("""\s*(?:-\s*topic|vevo|\bofficial)$""")
    private val tail = Regex("""\s+(?:official (?:music )?(?:audio|video|visualizer)|(?:music|lyrics?) video|with lyrics|explicit(?: version)?|uncensored|visualizer)$""")
    private val presentation = Regex("""(?:(?:official|music|lyric|lyrics|with|video|audio|visualizer|hd|hq|4k|explicit|uncensored|uncut|clean|version|original|album)(?:\s+|$))+""")
    private val versionWords = listOf(
        Version.EXTENDED to """(?:extended|extented|entended)(?: (?:club )?(?:mix|remix|version|edit|cut))?|(?:version|mix) extendid[ao]|extendid[ao]""",
        Version.EDIT to """(?:radio|single|album|video|short|tv) (?:edit|version|mix)|edit""",
        Version.REMIX to """remix(?:ed)?|rmx|rework|bootleg|mashup|flip|refix|vip|(?:club|dub|dance) mix""",
        Version.LIVE to """live|en vivo|ao vivo|en directo|in concert|concert|unplugged""",
        Version.ACOUSTIC to """acoustic|acustic[ao]|unplugged|stripped|piano(?: version)?|orchestral|symphonic|reimagined""",
        Version.KARAOKE to """karaoke|sing along""",
        Version.INSTRUMENTAL to """instrumental|drumless|backing track|no vocals?|without vocals?|off vocal|minus one|sin (?:voz|voces|letra)""",
        Version.VOCALS_ONLY to """a ?cappella|acapella|vocals? only|solo vo(?:z|ces)""",
        Version.FASTER to """sped ?up|speed(?:ed)? ?up|nightcore|fast version""",
        Version.SLOWER to """slowed(?: down)?|slow version|reverb|chopped|screwed|daycore""",
        Version.EFFECT to """8d|16d|bass boost(?:ed)?|lo fi""",
        Version.COVER to """cover|tribute|in the style of|originally performed by|made famous by""",
        Version.DEMO to """demo|outtake|rough mix|alternate (?:take|mix|version)|take \d+|unreleased""",
        Version.REMASTER to """remaster(?:ed)?""",
        Version.MONO to """mono""",
        Version.LANGUAGE to """(?:english|spanish|espanol|ingles|french|german|japanese|korean|portuguese|italian|latin) version|version (?:en|in) \w+""",
    ).map { (version, regex) -> version to Regex("""\b(?:$regex)\b""") }
    private val vocalLabels = versionWords.filter { it.first in setOf(Version.KARAOKE, Version.INSTRUMENTAL, Version.VOCALS_ONLY, Version.COVER) }
    private val karaokeLabel = versionWords.first { it.first == Version.KARAOKE }.second
    private val trailingVersions = setOf(Version.EXTENDED, Version.EDIT, Version.FASTER, Version.SLOWER, Version.VOCALS_ONLY, Version.INSTRUMENTAL, Version.KARAOKE)
    private val durationEdition = setOf(Version.EDIT, Version.REMASTER)
    private val contextualAlbum = setOf(Version.EXTENDED, Version.KARAOKE, Version.INSTRUMENTAL, Version.VOCALS_ONLY, Version.LIVE, Version.REMASTER, Version.DEMO, Version.COVER)
    private val liveAlbumLabel = Regex(
        """\b(?:live(?:$| (?:at|in|from|on stage|album|recording|sessions?)\b)|en vivo|en directo|ao vivo|in concert|concert|unplugged)\b"""
    )
    private val compilation = Regex("""\b(?:best of|greatest hits|anthology|collection|essential)\b""")
    private val ordinal = Regex("""\b([1-9]|10)\s*[ao]\b|\b(primer[oa]?|segund[oa]|tercer[oa]?|cuart[oa]|quint[oa]|sext[oa]|septim[oa]|octav[oa]|noven[oa]|decim[oa])\b""")
    private val ordinals = listOf("primer", "segund", "tercer", "cuart", "quint", "sext", "septim", "octav", "noven", "decim")

    private fun fold(text: String): String =
        Normalizer.normalize(text.lowercase(Locale.ROOT), Normalizer.Form.NFKD).replace(marks, "")
    private fun words(text: String): String = fold(text).replace(punctuation, " ").trim()
    private fun key(text: String): String = words(text).replace(" ", "")

    private fun artistKey(text: String): String {
        val normalized = words(fold(text).trim().replace(channelSuffix, "")).removePrefix("the ")
        return ordinal.replace(normalized) { match ->
            match.groupValues[1].ifBlank {
                (ordinals.indexOfFirst { match.groupValues[2].startsWith(it) } + 1).toString()
            }
        }.replace(" ", "")
    }

    private fun titleName(text: String, artists: Set<String>): Name {
        val pieces = fold(text).split(delimiter).toMutableList()
        fun artistPrefix(part: String): Boolean {
            val name = artistKey(part)
            return name in artists || part.split(performers).all { artistKey(it) in artists }
        }
        if (pieces.size > 1 && artistPrefix(pieces.first())) {
            pieces.removeAt(0)
        }
        val sections = mutableListOf<String>()
        val body = pieces.first().replace(brackets) { match ->
            val part = words(match.value)
            val flags = versionWords.filter { it.second.containsMatchIn(part) }
            if (flags.isNotEmpty()) sections += part
            if (flags.isNotEmpty() || featuringDecoration.matches(part) || presentation.matches(part)) " " else " $part "
        }
        var base = words(body)
        for (piece in pieces.drop(1)) {
            val part = words(piece)
            if (versionWords.any { it.second.containsMatchIn(part) }) sections += part
            else if (!presentation.matches(part) && !featuringDecoration.matches(part)) base += " $part"
        }
        base = base.replace(feature, "").trim()
        if (sections.isEmpty()) {
            val marker = versionWords.asSequence().filter { it.first in trailingVersions }
                .flatMap { it.second.findAll(base) }
                .filter { it.range.last == base.lastIndex && it.range.first > 0 }
                .minByOrNull { it.range.first }
            if (marker != null) {
                sections += marker.value
                base = base.substring(0, marker.range.first).trim()
            }
        }
        val detail = sections.joinToString(" ")
        return Name(base.replace(tail, "").replace(" ", ""), versionWords.filter {
            it.second.containsMatchIn(detail)
        }.mapTo(linkedSetOf()) { it.first }, detail, key(pieces.joinToString(" ")))
    }

    private fun albumVersions(album: String?, baseTitle: String): Set<Version> {
        val text = words(album.orEmpty())
        if (text.replace(" ", "") == baseTitle) return emptySet()
        val liveLabel = liveAlbumLabel.containsMatchIn(text) ||
            brackets.findAll(fold(album.orEmpty())).any { words(it.value) == "live" }
        return versionWords.filter { (version, pattern) ->
            version in contextualAlbum && pattern.containsMatchIn(text) &&
                (version != Version.LIVE || liveLabel)
        }
            .mapTo(linkedSetOf()) { it.first }
    }

    private fun editionRank(track: Track, item: Candidate): Int =
        ContentEditionPolicy.rank(track.explicit, item.explicit, item.title, item.album, track.title, track.album)

    fun compatibleAudioDuration(expected: Int?, actual: Int?): Boolean {
        if (expected == null || actual == null || expected <= 0 || actual <= 0) return true
        // A long intro/outro in a music video does not belong to the requested audio edition.
        return abs(expected - actual) <= (expected / 14).coerceIn(8, 18)
    }

    fun rank(
        track: Track,
        candidates: List<Candidate>,
        allowFeaturedCredits: Boolean = false,
    ): List<Match> {
        val expected = track.artist.split(',').map(::artistKey).filter(String::isNotBlank).toSet()
        val target = titleName(track.title, expected)
        if (expected.isEmpty() || target.title.isEmpty()) return emptyList()
        val requestedVersions = target.versions + albumVersions(track.album, target.title)
        val albumKey = key(track.album.orEmpty())
        val duration = track.duration
        val ranked = candidates.mapNotNull { item ->
            val source = item.source
            val trusted = source != Source.OTHER
            val credited = item.artists.map(::artistKey).filter(String::isNotBlank).toSet()
            val name = titleName(item.title, expected + credited)
            if (name.title != target.title) return@mapNotNull null
            val rawTitle = key(item.title)
            val combinedArtistNames = item.artists.flatMap { it.split(performers) }.map(::artistKey).toSet()
            val performerMatches = expected.count { it in credited || it in combinedArtistNames }
            val difference = if (item.duration != null && duration != null) abs(item.duration - duration) else null
            val tight = difference != null && difference <= 3
            // Some catalogue rows omit a guest from the artist list and credit
            // them only in "(feat. …)". Match full names in that credit, not
            // short substrings in the song title.
            val featured = if (allowFeaturedCredits && tight && performerMatches > 0) {
                brackets.findAll(fold(item.title)).flatMap { bracket ->
                    val credit = bracket.groups[1]?.value ?: bracket.groups[2]?.value.orEmpty()
                    val names = featuredArtistCredit.matchEntire(credit.trim())?.groupValues?.get(1)
                    names?.split(performers).orEmpty().asSequence().map(::artistKey)
                }.toSet()
            } else emptySet()
            val combinedCredits = expected.count {
                it in credited || it in combinedArtistNames || it in featured || it.length >= 4 && rawTitle.contains(it)
            }
            val matchingAlbum = albumKey.isNotEmpty() && key(item.album.orEmpty()) == albumKey
            val creditedPrefix = delimiter.split(fold(item.title), limit = 2).takeIf { it.size == 2 }
                ?.firstOrNull()?.let { prefix ->
                    val names = prefix.split(performers).map(::artistKey).toSet() + artistKey(prefix)
                    expected.all { it.length >= 3 && it in names }
                } == true
            val exactCredits = combinedCredits == expected.size && (performerMatches > 0 ||
                creditedPrefix && difference != null && difference <= 2 ||
                source == Source.OFFICIAL_VIDEO && expected.all { it.length >= 4 && rawTitle.contains(it) })
            val assuredCredits = trusted && tight && (expected.size >= 3 && performerMatches >= expected.size - 1 ||
                performerMatches > 0 && matchingAlbum && combinedCredits >= expected.size - 1)
            val partialVideo = source == Source.OFFICIAL_VIDEO && performerMatches > 0 &&
                expected.size > 1 && difference != null && difference <= 2
            if (!exactCredits && !assuredCredits && !partialVideo) return@mapNotNull null

            val versionText = words(item.title + " " + item.album.orEmpty())
            val extraVocal = vocalLabels.any { (version, token) ->
                version !in requestedVersions && token.containsMatchIn(versionText) &&
                    !token.containsMatchIn(words(track.title))
            }
            if (extraVocal || Version.KARAOKE !in requestedVersions &&
                item.artists.any { karaokeLabel.containsMatchIn(words(it)) } &&
                !karaokeLabel.containsMatchIn(words(track.artist))) return@mapNotNull null

            val versions = name.versions + albumVersions(item.album, name.title)
            val exactVersion = versions == requestedVersions
            val editCompatible = exactCredits && versions - requestedVersions == setOf(Version.EDIT) &&
                (requestedVersions - versions).isEmpty() && (tight || matchingAlbum && difference == null)
            val remasterCompatible = exactCredits && requestedVersions - versions == setOf(Version.REMASTER) &&
                (versions - requestedVersions).isEmpty() && tight
            if (!exactVersion && !editCompatible && !remasterCompatible) return@mapNotNull null
            if (Version.REMIX in requestedVersions && target.detail != name.detail) {
                val marker = versionWords.first { it.first == Version.REMIX }.second
                val wanted = marker.replace(target.detail, "").trim()
                val offered = marker.replace(name.detail, "").trim()
                if (wanted.isNotBlank() && offered.isNotBlank() && wanted != offered ||
                    !matchingAlbum && !tight) return@mapNotNull null
            }
            val limit = if (trusted && exactCredits) maxOf(12, (duration ?: 0) * 15 / 100)
                else maxOf(6, (duration ?: 0) * 4 / 100)
            if (difference != null && difference > limit) return@mapNotNull null
            if (source != Source.CATALOGUE && !compatibleAudioDuration(duration, item.duration)) return@mapNotNull null

            val edition = editionRank(track, item)
            if (edition == ContentEditionPolicy.REJECT_CLEAN) return@mapNotNull null
            if (track.explicit == false && !item.explicit &&
                plainEditionLabel(item.title) && !plainEditionLabel(track.title)) return@mapNotNull null
            val evidence = when {
                exactVersion && exactCredits && trusted && tight && matchingAlbum -> 0
                exactVersion && exactCredits && trusted && tight -> 1
                exactVersion && exactCredits && tight -> 2
                exactVersion && assuredCredits -> 3
                exactVersion && exactCredits && trusted && matchingAlbum -> 4
                exactVersion && exactCredits && trusted -> 5
                editCompatible -> 6
                exactVersion && exactCredits -> 7
                partialVideo -> 8
                else -> 9
            }
            val verifiedDuration = difference != null && (evidence == 0 && difference <= 2 ||
                source == Source.CATALOGUE && evidence == 1 && difference <= 1)
            val exact = verifiedDuration && item.explicit == track.explicit &&
                (requestedVersions - durationEdition).isEmpty()
            Match(item, versions, performerMatches, difference, matchingAlbum, exact, evidence, edition,
                literalTitle = name.original == target.original)
        }
        return ranked.sortedWith(
            compareBy<Match> { if (track.explicit == true) it.edition else 0 }
                .thenBy { it.evidence }
                .thenBy { it.durationDifference ?: Int.MAX_VALUE }
                .thenByDescending { it.matchingArtists }
                .thenBy { it.candidate.source.ordinal }
                .thenByDescending { it.literalTitle }
                .thenBy { compilation.containsMatchIn(words(it.candidate.album.orEmpty())) },
        ).distinctBy { it.candidate.id }
    }

    private val explicitSuffix = Regex("""\bexplicit(?:\s+(?:version|audio|edition))?$""")
    private fun plainEditionLabel(title: String): Boolean = explicitSuffix.containsMatchIn(words(title))

    fun rejectsPlaybackTitle(track: Track, actualTitle: String): Boolean {
        if (actualTitle.isBlank()) return false
        val requested = titleName(track.title, emptySet())
        val actual = titleName(actualTitle, emptySet())
        val expected = requested.versions + albumVersions(track.album, requested.title)
        val incompatible = actual.versions - expected - durationEdition
        return incompatible.isNotEmpty() ||
            vocalLabels.any { (version, pattern) ->
                version !in expected && pattern.containsMatchIn(words(actualTitle)) &&
                    !pattern.containsMatchIn(words(track.title))
            } || track.explicit == false && plainEditionLabel(actualTitle) && !plainEditionLabel(track.title) ||
            editionRank(track, Candidate("", actualTitle, emptyList(), null, null, false, Source.OTHER)) == ContentEditionPolicy.REJECT_CLEAN
    }
}
