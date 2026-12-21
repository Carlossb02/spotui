package com.music.spotui.audio

import org.junit.Assert.*
import org.junit.Test

class TemporaryAudioWindowTest {
    @Test fun previousIsReleasedOnlyWhenFollowingTrackEnds() {
        val window = TemporaryAudioWindow()
        window.register("A", "audioA")
        window.playing("A")
        window.ended("A")
        window.register("B", "audioB")
        window.playing("B")
        window.playing("B")
        assertTrue(window.prune(emptySet()).isEmpty())
        window.ended("B")
        assertEquals(setOf("audioA"), window.prune(emptySet()))
        assertEquals(setOf("audioB"), window.keys())
    }

    @Test fun skipsAndReorderedQueueRetainOnlyRelevantAudio() {
        val window = TemporaryAudioWindow()
        for (q in listOf("A","B","C","D","E")) window.register(q, q)
        window.playing("A")
        window.playing("B")
        assertEquals(setOf("C"), window.prune(setOf("E", "D")))
        window.playing("E")
        assertEquals(setOf("A"), window.prune(setOf("D")))
        window.stopped()
        assertEquals(setOf("B","D","E"), window.prune(emptySet()))
    }

    @Test fun sharedRecordingIsProtectedAndReplacementFreesOldStream() {
        val window = TemporaryAudioWindow()
        window.register("one", "same")
        window.register("two", "same")
        window.playing("one")
        assertTrue(window.prune(emptySet()).isEmpty())
        window.register("one", "replacement")
        assertEquals(setOf("same"), window.prune(emptySet()))
    }

    @Test fun noRestartWhileAudioAdvancesOrPausedAndOnlyOnceAtAStall() {
        val guard = BufferStallGuard()
        assertFalse(guard.shouldRestart(0, true, 12, 12))
        assertFalse(guard.shouldRestart(7900, true, 12, 1200))
        assertFalse(guard.shouldRestart(15800, true, 12, 1200))
        assertTrue(guard.shouldRestart(15900, true, 12, 1200))
        assertFalse(guard.shouldRestart(25000, true, 12, 1200))
        assertFalse(guard.shouldRestart(28000, false, 3200, 3200))
        assertFalse(guard.shouldRestart(40000, true, 3200, 3200))
        assertTrue(guard.shouldRestart(48000, true, 3200, 3200))
    }
}
