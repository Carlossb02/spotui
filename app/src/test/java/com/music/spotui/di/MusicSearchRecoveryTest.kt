package com.music.spotui.di

import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test

class MusicSearchRecoveryTest {
    @Test fun expired403WithStalledProbeDoesNotFanOutOrLoseTheRetry() = runBlocking {
        var clock = 0L
        val recovery = MusicSearchRecovery(probeMs = 80) { clock }
        recovery.refused(403, null, reason = "PERMISSION_DENIED")
        clock += 1000
        assertEquals(0L, recovery.remainingMs())
        assertTrue(recovery.recovering)
        var requests = 0
        val waiting = (1..8).map {
            async {
                recovery.search<String>(pause = { clock += it }) { fresh ->
                    assertTrue(fresh)
                    requests++
                    awaitCancellation()
                }
            }
        }
        assertTrue(withTimeout(2000) { waiting.awaitAll() }.all { it.isEmpty() })
        assertEquals(1, requests)
        assertEquals(1L, recovery.failureCount)
        assertEquals(1L, recovery.probeFailures)
        assertEquals("HTTP 403 · PERMISSION_DENIED", recovery.lastRefusal)
        assertEquals(1000L, recovery.remainingMs())
        clock += recovery.remainingMs()
        recovery.search<String> { fresh -> assertTrue(fresh); emptyList() }
        assertFalse(recovery.recovering)
        val hits = recovery.search(pause = { clock += it }) { fresh -> assertFalse(fresh); listOf("hit") }
        assertEquals(listOf("hit"), hits)
    }

    @Test fun probeCancellationDoesNotCreateACooldownAndNewRefusalTakesPrecedence() = runBlocking {
        var clock = 0L
        val recovery = MusicSearchRecovery { clock }
        recovery.refused(403, "1")
        clock += 1000
        val active = launch(start = CoroutineStart.UNDISPATCHED) {
            recovery.search<String> { awaitCancellation() }
        }
        active.cancelAndJoin()
        assertEquals(0L, recovery.probeFailures)
        clock += 500
        recovery.search<String> { recovery.refused(429, "45"); null }
        assertEquals(45000L, recovery.remainingMs())
        assertEquals(0L, recovery.probeFailures)
    }

    @Test fun freshConnectionOnlyAfterCooldownThenNormalReuse() = runBlocking {
        var clock = 0L
        val recovery = MusicSearchRecovery { clock }
        recovery.refused(429, null)
        recovery.refused(429, null)
        assertEquals(1000L, recovery.remainingMs())
        assertTrue(recovery.search<String> { error("too early") }.isEmpty())
        clock = 1000
        recovery.search<String> { fresh ->
            assertTrue(fresh)
            recovery.refused(429, null)
            emptyList()
        }
        assertEquals(2000L, recovery.remainingMs())
        clock += 2000
        recovery.search { fresh -> assertTrue(fresh); listOf("success") }
        assertEquals(listOf("next"), recovery.search(pause = { clock += it }) { fresh -> assertFalse(fresh); listOf("next") })
    }
    @Test fun backgroundSpacingNeverDelaysNormalTapAndRespectsNewRefusal() = runBlocking {
        var clock = 0L
        val recovery = MusicSearchRecovery { clock }
        val starts = mutableListOf<Long>()
        suspend fun lookup(active: Boolean) = recovery.search(active, { clock += it }) {
            starts.add(clock)
            listOf("ok")
        }
        lookup(false)
        lookup(true)
        lookup(false)
        assertEquals(listOf(0L, 0L, 300L), starts)
        val blocked = recovery.search<String>(false, { recovery.refused(429, "10") }) {
            error("a refusal while waiting must prevent the next call")
        }
        assertTrue(blocked.isEmpty())
        clock += 10000
        lookup(true)
        lookup(true)
        lookup(false)
        assertEquals(listOf(10300L, 10550L, 11500L), starts.takeLast(3))
        clock += 61000
        lookup(true)
        lookup(true)
        assertEquals(starts.last(), starts[starts.lastIndex - 1])
    }

    @Test fun expiredDuringLookupStillRetriesOnceButOrdinaryMissStops() = runBlocking {
        var clock = 0L
        val recovery = MusicSearchRecovery { clock }
        var calls = 0
        val result = recovery.recover<String>({ true }, { fail() }, keepRetrying = true) {
            if (++calls == 1) {
                recovery.refused(429, "1")
                clock += 1500
            }
            null
        }
        assertNull(result)
        assertEquals(2, calls)
    }

    @Test fun queuedAudioNeedsSameEditQualityVersionAndEveryByte() {
        val audio = QueueAudio("edited/high", "expired", "key", 4096L, "YouTube", "high", "video")
        assertTrue(audio.reusable("edited/high", "video") { key, bytes -> key == "key" && bytes == 4096L })
        assertTrue(audio.reusable("edited/high", null) { _, _ -> true })
        assertFalse(audio.reusable("edited/high", "alternative") { _, _ -> true })
        assertFalse(audio.reusable("edited/low", "video") { _, _ -> true })
        assertFalse(audio.reusable("edited/high", "video") { _, bytes -> bytes <= 4095L })
    }

    @Test fun activePlayerRecoversAfterRepeatedRefusalsAndExtendedDeadline() = runBlocking {
        var clock = 0L
        val recovery = MusicSearchRecovery { clock }
        var calls = 0
        val result = recovery.recover({ true }, { clock += it }, keepRetrying = true) {
            when (++calls) {
                1 -> { recovery.refused(429, null); null }
                2 -> { recovery.refused(429, "120"); null }
                else -> "ready"
            }
        }
        assertEquals("ready", result)
        assertEquals(121000L, clock)
        assertEquals(3, calls)
    }

    @Test fun stopDuringSecondWaitPreventsRestart() = runBlocking {
        var active = true
        var clock = 0L
        var calls = 0
        val recovery = MusicSearchRecovery { clock }
        recovery.recover<String>({ active }, { clock += it; active = calls < 2 }, keepRetrying = true) {
            calls++
            recovery.refused(429, "2")
            null
        }
        assertEquals(2, calls)
    }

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
