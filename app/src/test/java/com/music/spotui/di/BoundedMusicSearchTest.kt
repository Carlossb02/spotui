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
}
