package com.music.spotui.di

import com.music.spotui.di.RecordingSelectionPolicy.Evidence
import org.junit.Assert.*
import org.junit.Test

class RecordingSelectionPolicyTest {
    @Test fun recognizesExtraAudioWithoutTreatingShortOrUnknownStreamsAsExtra() {
        assertTrue(RecordingSelectionPolicy.hasExtraAudio(212_000L, 224_000L))
        assertFalse(RecordingSelectionPolicy.hasExtraAudio(212_000L, 215_000L))
        assertFalse(RecordingSelectionPolicy.hasExtraAudio(212_000L, 190_000L))
        assertFalse(RecordingSelectionPolicy.hasExtraAudio(212_000L, null))
        assertFalse(RecordingSelectionPolicy.hasExtraAudio(null, 224_000L))
    }

    @Test fun aReplacementMustBeCloseToTheSpotifyDurationInBothDirections() {
        assertTrue(RecordingSelectionPolicy.matchesAudioDuration(212_000L, 213_000L))
        assertFalse(RecordingSelectionPolicy.matchesAudioDuration(212_000L, 224_000L))
        assertFalse(RecordingSelectionPolicy.matchesAudioDuration(212_000L, 190_000L))
        assertFalse(RecordingSelectionPolicy.matchesAudioDuration(212_000L, null))
    }

    @Test fun matchingLengthAloneCannotPromoteAnUnofficialUpload() {
        assertTrue(RecordingSelectionPolicy.corroboratesDurationAlternative(true, true, false, 1))
        assertFalse(RecordingSelectionPolicy.corroboratesDurationAlternative(false, true, false, 1))
        assertFalse(RecordingSelectionPolicy.corroboratesDurationAlternative(true, false, false, 1))
        assertFalse(RecordingSelectionPolicy.corroboratesDurationAlternative(true, true, true, 1))
        assertFalse(RecordingSelectionPolicy.corroboratesDurationAlternative(true, true, false, null))
    }

    @Test fun excludesVocalSubstitutesEvenWithoutBracketsOrFromKaraokeChannel() {
        val vocals = RecordingSelectionPolicy.VocalVersions("A Different Night", "Midnight Lights")
        assertTrue(vocals.rejects("A Different Night (Versión Karaoke)", null, "Artist"))
        assertTrue(vocals.rejects("A Different Night", null, "Studio Karaoke"))
        assertTrue(vocals.rejects("A Different Night - Explicit / Sin letra", null, "Artist"))
        assertTrue(vocals.rejects("A Different Night (Acapella)", null, "Artist"))
        assertFalse(vocals.rejects("A Different Night (Official Lyric Video)", null, "Artist"))
    }

    @Test fun keepsRequestedKaraokeAndInstrumentalRecordings() {
        val karaoke = RecordingSelectionPolicy.VocalVersions("A Different Night (Karaoke)", null)
        assertFalse(karaoke.rejects("A Different Night (Karaoke backing track)", null, "Artist"))
        val instrumental = RecordingSelectionPolicy.VocalVersions("A Different Night", "Instrumental Versions")
        assertFalse(instrumental.rejects("A Different Night (Instrumental)", null, "Artist"))
        assertTrue(instrumental.rejects("A Different Night (Karaoke)", null, "Artist"))
    }

    @Test fun normalizesOrdinalSpellingWithoutTreatingDifferentArtistsAsAliases() {
        assertTrue(RecordingSelectionPolicy.sameOrdinalArtist("La 7ª Avenida", "La Séptima Avenida"))
        assertTrue(RecordingSelectionPolicy.sameOrdinalArtist("La 7a Avenida", "La 7.ª Avenida - Topic"))
        assertFalse(RecordingSelectionPolicy.sameOrdinalArtist("La 7ª Avenida", "La Quinta Avenida"))
        assertFalse(RecordingSelectionPolicy.sameOrdinalArtist("La 7ª Avenida", "Séptima"))
        assertFalse(RecordingSelectionPolicy.sameOrdinalArtist("Room 7", "Room Seven"))
    }

    @Test fun replacesLongerCatalogRecordingOnlyWithDurationAndEditionEvidence() {
        val catalog = Evidence(15, ContentEditionPolicy.UNKNOWN, trustedRecording = true, weakExplicit = false)
        val officialVideo = catalog.copy(durationDifference = 0)
        assertTrue(RecordingSelectionPolicy.shouldCheckVideo(catalog, 9))
        assertTrue(RecordingSelectionPolicy.canReplace(catalog, officialVideo, 9, officialVideo = true))
        assertFalse(RecordingSelectionPolicy.canReplace(catalog, officialVideo, 9, officialVideo = false))
        assertFalse(RecordingSelectionPolicy.canReplace(catalog, officialVideo.copy(trustedRecording = false), 9, true))
        assertFalse(RecordingSelectionPolicy.canReplace(catalog, officialVideo.copy(durationDifference = 3), 9, true))
        assertFalse(RecordingSelectionPolicy.canReplace(catalog.copy(editionRank = ContentEditionPolicy.BADGE_EXPLICIT), officialVideo, 9, true))
        val closeCatalog = catalog.copy(durationDifference = 2)
        assertFalse(RecordingSelectionPolicy.shouldCheckVideo(closeCatalog, 9))
        assertFalse(RecordingSelectionPolicy.canReplace(closeCatalog, officialVideo, 9, true))
    }

    @Test fun checksEditionLabelsHiddenBySearchBeforePlaying() {
        val title = "A Different Night"
        assertTrue(RecordingSelectionPolicy.rejectsResolvedTitle(title, "Album", title, "$title (Explicit)", false))
        assertTrue(RecordingSelectionPolicy.rejectsResolvedTitle(title, "Album", title, "$title (Instrumental)", true))
        assertFalse(RecordingSelectionPolicy.rejectsResolvedTitle(title, "Album", title, "$title (Explicit)", true))
        assertFalse(RecordingSelectionPolicy.rejectsResolvedTitle(title, "Album", title, "$title (Explicit)", null))
        assertFalse(RecordingSelectionPolicy.rejectsResolvedTitle(title, "Album", title, "$title (Official Video)", false))
    }

    @Test fun neverSubstitutesAnExtendedMixForTheOriginal() {
        val standard = RecordingSelectionPolicy.MixLength("A Different Night", "Midnight Lights")
        assertTrue(standard.rejects("A Different Night (Extended Mix)", null))
        assertTrue(standard.rejects("A Different Night - Entended Mix", null))
        assertTrue(standard.rejects("A Different Night", "Midnight Lights (Versión extendida)"))
        assertTrue(standard.rejects("A Different Night (Extended)", null))
        assertFalse(standard.rejects("A Different Night (Official Music Video)", null))
        assertFalse(standard.rejects("Unextended", null))
        assertTrue(RecordingSelectionPolicy.rejectsResolvedTitle(
            "A Different Night", null, "A Different Night", "A Different Night (Extended Mix)", true,
        ))
    }

    @Test fun allowsTheExactLongEditionWhenRequested() {
        val extended = RecordingSelectionPolicy.MixLength("A Different Night", "Midnight Lights (Extended Mix)")
        assertFalse(extended.rejects("A Different Night (Extended Mix)", null))
    }

    @Test fun alternateCreditOnlyQualifiesWithTwoCorroboratingPerformers() {
        assertTrue(RecordingSelectionPolicy.corroboratedCredits(expected = 3, matched = 2, credited = 3))
        assertTrue(RecordingSelectionPolicy.corroboratedCredits(expected = 3, matched = 2, credited = 2))
        assertFalse(RecordingSelectionPolicy.corroboratedCredits(expected = 3, matched = 1, credited = 3))
        assertFalse(RecordingSelectionPolicy.corroboratedCredits(expected = 2, matched = 1, credited = 2))
        assertFalse(RecordingSelectionPolicy.corroboratedCredits(expected = 3, matched = 2, credited = 4))
    }

    @Test fun distrustsBareExplicitLabelWithoutDemotingABadgeOrUncensoredClaim() {
        assertTrue(RecordingSelectionPolicy.weakExplicitLabel("A Different Night Explicit"))
        assertTrue(RecordingSelectionPolicy.weakExplicitLabel("A Different Night (Explicit Version)"))
        assertFalse(RecordingSelectionPolicy.weakExplicitLabel("A Different Night (Uncensored) - Explicit"))
        val label = Evidence(1, ContentEditionPolicy.BADGE_EXPLICIT, trustedRecording = false, weakExplicit = true)
        val official = Evidence(2, label.editionRank, trustedRecording = true, weakExplicit = false)
        assertFalse(RecordingSelectionPolicy.canReplace(
            label.copy(editionRank = ContentEditionPolicy.LABEL_EXPLICIT),
            official.copy(editionRank = ContentEditionPolicy.UNKNOWN), 10, true,
        ))
        assertTrue(RecordingSelectionPolicy.canReplace(label, official, 10, officialVideo = false))
        assertFalse(RecordingSelectionPolicy.canReplace(label, official.copy(trustedRecording = false), 10, true))
        assertFalse(RecordingSelectionPolicy.canReplace(label, official.copy(durationDifference = null), 10, true))
        assertFalse(RecordingSelectionPolicy.canReplace(label.copy(weakExplicit = false), official, 10, true))
    }
}
