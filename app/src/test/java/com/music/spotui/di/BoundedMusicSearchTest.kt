package com.music.spotui.di

import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test

class BoundedMusicSearchTest {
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
