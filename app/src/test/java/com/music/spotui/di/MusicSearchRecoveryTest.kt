package com.music.spotui.di

import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test

class MusicSearchRecoveryTest {
    @Test fun burstKeepsEveryQueryAndOnlyPacesExcessStarts() = runBlocking {
        var clock = 0L
        val guard = MusicSearchRecovery { clock }
        val results = (1..8).map { q -> guard.search(pause = { clock += it }) { listOf(q) }.single() }
        assertEquals((1..8).toList(), results)
        assertEquals(700L, clock)
    }

    @Test fun sustainedBackgroundTrafficSlowsDownWithoutHoldingTheFirstTap() = runBlocking {
        var clock = 0L
        val guard = MusicSearchRecovery { clock }
        suspend fun lookup(tap: Boolean = false) =
            guard.search(tap, pause = { clock += it }) { listOf(clock) }.single()
        repeat(5) { lookup() }
        val before = clock
        assertEquals(before, lookup(true))
        assertEquals(before + 650L, lookup())
        clock += 5000L
        val afterRest = lookup()
        assertEquals(afterRest + 300L, lookup())
    }

    @Test fun rapidSkipsOnlyDelayColdStartsAndCreditTimeAlreadySpent() {
        var clock = 0L
        val window = MusicSkipWindow { clock }
        window.select("first")
        assertEquals(0L, window.remaining("first"))
        repeat(10) {
            clock += 100
            window.select(it.toString())
            clock += 40
            assertEquals(180L, window.remaining(it.toString()))
            assertEquals(0L, window.remaining("other"))
        }
        clock += 180
        assertEquals(0L, window.remaining("9"))
        clock += 2000
        window.select("normal")
        assertEquals(0L, window.remaining("normal"))
    }

    @Test fun failedProbeCannotBlockFollowingSongsOrRestartTheGlobalWait() = runBlocking {
        var clock = 0L
        val recovery = MusicSearchRecovery(probeMs = 80) { clock }
        recovery.refused(403, null, reason = "PERMISSION_DENIED")
        clock += 1000
        assertTrue(recovery.recovering)
        var calls = 0
        val first = recovery.recover<String>({ true }, { fail("unexpected global wait") }, keepRetrying = true) {
            recovery.search<String>(pause = { clock += it }) {
                if (++calls == 1) awaitCancellation()
                listOf("same song")
            }.singleOrNull()
        }
        assertEquals("same song", first)
        assertEquals(2, calls)
        assertFalse(recovery.recovering)
        assertEquals(0L, recovery.remainingMs())
        assertEquals(1L, recovery.probeFailures)
        assertEquals("HTTP 403 · PERMISSION_DENIED", recovery.lastRefusal)
        repeat(12) { index ->
            assertEquals(listOf(index), recovery.search(pause = { clock += it }) { listOf(index) })
        }
    }

    @Test fun skipWhilePreloadProbeIsStuckReleasesWaitingPlayer() = runBlocking {
        var clock = 0L
        val recovery = MusicSearchRecovery(probeMs = 80) { clock }
        recovery.search<String>(false) { recovery.refused(403, null, background = true); null }
        clock += 10000
        val stalled = async(start = CoroutineStart.UNDISPATCHED) {
            recovery.search<String>(false) { awaitCancellation() }
        }
        val next = withTimeout(2000) {
            recovery.search(pause = { clock += it }) { listOf("next") }
        }
        assertTrue(stalled.await().isEmpty())
        assertEquals(listOf("next"), next)
        assertFalse(recovery.recovering)
        assertEquals(2L, recovery.backgroundCount)
        assertEquals(1L, recovery.backgroundRejections)
        assertEquals(0L, recovery.remainingMs())
    }

    @Test fun queuedLookupsCannotStealForegroundRecovery() = runBlocking {
        var clock = 0L
        val recovery = MusicSearchRecovery { clock }
        recovery.refused(403, "2")
        clock += 2000
        repeat(8) {
            assertTrue(recovery.search<String>(false) { error("preload stole recovery") }.isEmpty())
        }
        assertEquals(listOf("chosen"), recovery.search { listOf("chosen") })
        assertFalse(recovery.deferPreload())
        assertEquals(listOf("next"), recovery.search(false, { clock += it }) { listOf("next") })
    }

    @Test fun failedBackgroundProbeNeverBlocksAnInteractiveRequest() = runBlocking {
        var clock = 0L
        val recovery = MusicSearchRecovery { clock }
        recovery.refused(403, null)
        clock += 10000
        assertTrue(recovery.search<String>(false) { null }.isEmpty())
        assertTrue(recovery.deferPreload())
        assertFalse(recovery.recovering)
        assertEquals(0L, recovery.remainingMs())
        assertEquals(listOf("play"), recovery.search(pause = { clock += it }) { listOf("play") })
        clock += 8000
        assertFalse(recovery.deferPreload())
    }

    @Test fun persistentRefusalsHaveFiniteRetriesAndKeepServerDeadline() = runBlocking {
        var clock = 0L
        var calls = 0
        val recovery = MusicSearchRecovery { clock }
        val result = recovery.recover<String>({ true }, { clock += it }, keepRetrying = true) {
            check(++calls <= 3)
            recovery.refused(429, "10")
            null
        }
        assertNull(result)
        assertEquals(3, calls)
        assertEquals(10000L, recovery.remainingMs())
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

    @Test fun onlySearchAfterCooldownThenNormalReuse() = runBlocking {
        var clock = 0L
        val recovery = MusicSearchRecovery { clock }
        recovery.refused(429, null)
        recovery.refused(429, null)
        assertEquals(1000L, recovery.remainingMs())
        assertTrue(recovery.search<String> { error("too early") }.isEmpty())
        clock = 1000
        recovery.search<String> {
            assertTrue(recovery.recovering)
            recovery.refused(429, null)
            emptyList()
        }
        assertEquals(2000L, recovery.remainingMs())
        clock += 2000
        recovery.search { listOf("success") }
        assertEquals(listOf("next"), recovery.search(pause = { clock += it }) { assertFalse(recovery.recovering); listOf("next") })
    }
    @Test fun paceAdditionalQueriesWithoutDelayingTheNextTap() = runBlocking {
        var clock = 0L
        val recovery = MusicSearchRecovery { clock }
        suspend fun start(extra: Boolean) = recovery.search<Long>(variant = extra, pause = { clock += it }) {
            listOf(clock)
        }.single()
        assertEquals(0L, start(false))
        assertEquals(160L, start(true))
        assertEquals(320L, start(true))
        assertEquals(320L, start(false))
        clock += 300L
        assertEquals(620L, start(true))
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
