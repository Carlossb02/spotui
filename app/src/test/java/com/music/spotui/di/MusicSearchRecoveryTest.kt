package com.music.spotui.di

import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class MusicSearchRecoveryTest {
    @Test fun rejectionThenRecoveryUsesOneAutomaticRetry() = runBlocking {
        var clock = 50L
        val recovery = MusicSearchRecovery { clock }
        var calls = 0
        val audio = recovery.recover({ true }, { clock += it }) {
            if (++calls == 1) {
                recovery.refused(429, "12")
                recovery.refused(503, "1")
                null
            } else "audio"
        }
        assertEquals("audio", audio)
        assertEquals(12050L, clock)
        assertEquals(2, calls)
    }

    @Test fun noRetryAfterSkipOrExtendedRefusal() = runBlocking {
        var clock = 10L
        val recovery = MusicSearchRecovery { clock }
        recovery.refused(429, "2")
        var active = true
        var calls = 0
        recovery.recover<String>({ active }, { active = false; clock += it }) { calls++; null }
        assertEquals(1, calls)
        recovery.refused(429, "120")
        recovery.recover<String>({ true }, { fail() }) { calls++; null }
        assertEquals(2, calls)
        assertEquals(120_000L, recovery.remainingMs())
    }

    @Test fun localAudioDoesNotWaitForSearch() = runBlocking {
        val recovery = MusicSearchRecovery { 0L }
        recovery.refused(429, "Thu, 01 Jan 1970 00:00:15 GMT")
        assertEquals(15000L, recovery.remainingMs())
        assertEquals("local", recovery.recover({ true }, { fail() }) { "local" })
    }

    @Test fun onlyMatchingAutomaticEditionCanRecover() {
        val info = StreamSelectionInfo("abcdefghijk", explicit = true, recordingMatch = true)
        assertEquals(info.videoId, info.reusableVideo(true))
        assertNull(info.reusableVideo(false))
        assertNull(info.copy(recordingMatch = false).reusableVideo(true))
        assertNull(info.copy(mode = "Manual").reusableVideo(true))
        assertNull(info.copy(videoId = "bad").reusableVideo(true))
    }
}
