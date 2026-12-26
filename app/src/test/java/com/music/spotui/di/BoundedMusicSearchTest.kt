package com.music.spotui.di

import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test

class BoundedMusicSearchTest {
    @Test fun stalledSearchRetriesOnNewTransportWithTheSameQuery() = runBlocking {
        val gate = SearchTransportRenewal { 0L }
        val search = BoundedMusicSearch(1, 100)
        val starts = mutableListOf<Long>()
        val hits = search.run(onTimeout = { gate.rotate(starts.last()) {} }) {
            starts.add(gate.generation)
            if (starts.size == 1) awaitCancellation()
            listOf("preferred", "second")
        }
        assertEquals(listOf(0L, 1L), starts)
        assertEquals(listOf("preferred", "second"), hits)
    }

    @Test fun oldTimeoutsAndParallelFailuresCannotCycleHealthyTransports() {
        var clock = 0L
        val gate = SearchTransportRenewal { clock }
        var rotations = 0
        assertTrue(gate.rotate(0) { rotations++ })
        assertFalse(gate.rotate(1) { rotations++ })
        clock += 16000
        assertFalse(gate.rotate(0) { rotations++ })
        assertTrue(gate.rotate(1) { rotations++ })
        assertTrue(gate.rotate(null) { rotations++ })
        assertEquals(3, rotations)
    }

    @Test fun stalledTransportCannotHideReadyAudioForTheSameRecording() = runBlocking {
        var stalls = 0
        val result = withTimeout(2000) {
            val prepared = async { "same recording" }
            musicStage<String?>(50, { stalls++ }) {
                // Transport wrappers may catch cancellation and return null.
                runCatching { awaitCancellation() }.getOrNull()
            } ?: prepared.await()
        }
        assertEquals("same recording", result)
        assertEquals(1, stalls)
        assertNull(musicStage<String?>(500, { fail() }) { null })
    }

    @Test fun lateQueueCompletionAvoidsAnotherLookup() = runBlocking {
        var starts = 0
        val result = awaitMusicResolution<String>(50, { fail() }, { fail() },
            retryIfActive = { true }, recover = { "cached" }) {
            starts++
            awaitCancellation()
        }
        assertEquals("cached", result)
        assertEquals(1, starts)
    }

    @Test fun retryDeadlineIsBoundedAndNeverSwallowsStop() = runBlocking {
        for (stop in listOf(false, true)) {
            var active = true
            var starts = 0
            var timeouts = 0
            withTimeout(2000) {
                val result = awaitMusicResolution<String>(60, { fail() }, { timeouts++ },
                    retryIfActive = { active }, recover = { active = !stop; null }) {
                    starts++
                    awaitCancellation()
                }
                assertNull(result)
            }
            assertEquals(if (stop) 1 else 2, starts)
            assertEquals(if (stop) 0 else 1, timeouts)
        }
    }

    @Test fun repeatedPlaybackAfterStallsRecoversWithoutManualTap() = runBlocking {
        var retries = 0
        repeat(12) { index ->
            var starts = 0
            val result = awaitMusicResolution<Int>(60, { fail() }, { fail() },
                retryIfActive = { true }, recover = { retries++; null }) {
                if (++starts == 1 && index % 4 == 3) awaitCancellation()
                index
            }
            assertEquals(index, result)
        }
        assertEquals(3, retries)
    }

    @Test fun stalledSearchReleasesSlotAndRetries() = runBlocking {
        val search = BoundedMusicSearch(1, 50)
        val timeouts = mutableListOf<Int>()
        var attempts = 0
        val result = search.run({ timeouts.add(it) }) {
            if (++attempts == 1) awaitCancellation()
            listOf("B", "A")
        }
        assertEquals(listOf(1), timeouts)
        assertEquals(listOf("B", "A"), result)
    }

    @Test fun stalledRequestsCannotBlockNextTrack() = runBlocking {
        val search = BoundedMusicSearch(1, 50)
        var failures = 0
        withTimeout(2000) {
            assertTrue(search.run<String>({ failures++ }) { awaitCancellation() }.isEmpty())
            assertEquals(2, failures)
            assertEquals(listOf(1), search.run({ fail() }) { listOf(1) })
        }
    }

    @Test fun cancellationDoesNotStartAnotherRequest() = runBlocking {
        val search = BoundedMusicSearch(1)
        var calls = 0
        val work = launch(start = CoroutineStart.UNDISPATCHED) {
            search.run<String>({ fail() }) { calls++; awaitCancellation() }
        }
        work.cancelAndJoin()
        assertEquals(1, calls)
    }
    @Test fun queuedLookupHasDeadlineEvenBeforePermit() = runBlocking {
        val search = BoundedMusicSearch(1, 80)
        val holding = CompletableDeferred<Unit>()
        val first = launch(start = CoroutineStart.UNDISPATCHED) {
            search.run<String>({}) {
                withContext(NonCancellable) { holding.await() }
                emptyList()
            }
        }
        try {
            var attempts = 0
            withTimeout(1500) {
                val result = search.run<String>({ attempts++ }) { error("permit should still be held") }
                assertTrue(result.isEmpty())
            }
            assertEquals(2, attempts)
        } finally {
            holding.complete(Unit)
            first.cancelAndJoin()
        }
    }

    @Test fun sharedProducerCancellationRecoversSameRequest() = runBlocking {
        var calls = 0
        var interruptions = 0
        val result = awaitMusicResolution<String>(1000, { interruptions++ }, { fail() }) {
            if (++calls == 1) throw CancellationException("producer stopped")
            "same track"
        }
        assertEquals(1, interruptions)
        assertEquals("same track", result)
    }

    @Test fun wholeResolutionDeadlineIncludesRetry() = runBlocking {
        var calls = 0
        var expired = 0
        val result = awaitMusicResolution<String>(100, {}, { expired++ }) {
            if (++calls == 1) throw CancellationException("producer stopped")
            awaitCancellation()
        }
        assertNull(result)
        assertEquals(2, calls)
        assertEquals(1, expired)
    }

    @Test fun skipNeverRestartsOrShowsTimeout() = runBlocking {
        var calls = 0
        val job = launch(start = CoroutineStart.UNDISPATCHED) {
            awaitMusicResolution<String>(1000, { fail() }, { fail() }) { calls++; awaitCancellation() }
        }
        job.cancelAndJoin()
        assertEquals(1, calls)
    }

    @Test fun normalMissIsNotATimeout() = runBlocking {
        assertNull(awaitMusicResolution<String>(1000, { fail() }, { fail() }) { null })
    }
}
