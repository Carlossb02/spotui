package com.metrolist.spotify

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.*
import org.junit.Test

class SpotifyPhraseSearchTest {
    private val item = """{"__typename":"TrackResponseWrapper","_uri":"spotify:track:1234567890123456789012","data":{"__typename":"Track","name":"Una canción","contentRating":{"label":"EXPLICIT"}}}"""
    private fun parse(json: String, marked: Boolean = false) =
        Spotify.searchTrackRows(Json.parseToJsonElement(json).jsonObject, marked)

    @Test fun unseenSongCanBeFoundFromSongsTabAlone() {
        val result = parse("""{"tracksV2":{"items":[{"matchedFields":["LYRICS"],"item":$item}]}}""").single()
        assertTrue(result.second)
        assertTrue(result.first.explicit)
        assertEquals("1234567890123456789012", result.first.id)
    }

    @Test fun duplicateTopHitAddsEvidenceWithoutDuplicatingTrack() {
        val json = """{"tracksV2":{"items":[{"item":$item}]},"topResultsV2":{"itemsV2":[{"matchedFields":[{"type":"LYRICS"}],"item":$item}]}}"""
        assertTrue(parse(json).single().second)
        assertTrue(parse(json, true).single().second)
    }

    @Test fun unknownFieldsDoNotLabelOrdinaryHits() {
        val json = """{"tracksV2":{"items":[null,{},{"item":$item,"matchedFields":["TITLE"]},{"item":{"data":{"__typename":"Episode"}}}]}}"""
        assertFalse(parse(json).single().second)
        assertTrue(parse(json, true).isEmpty())
    }
}
