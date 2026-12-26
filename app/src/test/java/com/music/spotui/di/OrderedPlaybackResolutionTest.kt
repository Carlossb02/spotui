package com.music.spotui.di

import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.atomic.AtomicInteger

class OrderedPlaybackResolutionTest {
    @Test fun slowFailuresCountTowardsBackoffWithoutDroppingRetries() {
        assertEquals(1000L, musicRetryDelay(1, 0))
        assertEquals(150L, musicRetryDelay(1, 1600))
        assertEquals(1200L, musicRetryDelay(2, 800))
        assertEquals(150L, musicRetryDelay(2, 8000))
    }

    @Test fun fastestCandidateDoesNotReplaceFirstMatchingRecording() = runBlocking {
        val result = orderedFirstNotNull(listOf("preferred", "faster"), 2) { value, index ->
            delay(if (index == 0) 50 else 1)
            value
        }
        assertEquals("preferred", result)
    }
    @Test fun lowerRankedWorkCanFinishBeforePreferredWithoutChangingWinner() = runBlocking {
        val lowerRankedFinished = CompletableDeferred<Unit>()
        val result = withTimeout(5_000L) {
            orderedFirstNotNull(listOf("preferred", "fallback"), 2) { candidate, index ->
                if (index == 0) lowerRankedFinished.await()
                else lowerRankedFinished.complete(Unit)
                candidate
            }
        }
        assertEquals("preferred", result)
    }
    @Test fun failedHigherRankedCandidateFallsBackInOriginalOrder() = runBlocking {
        val result = orderedFirstNotNull(listOf(0, 1, 2), 2) { value, _ ->
            delay(if (value == 1) 30 else 1)
            value.takeIf { it > 0 }
        }
        assertEquals(1, result)
    }
    @Test fun resolutionStaysBoundedAndCancelsUnusedRequests() = runBlocking {
        val active = AtomicInteger()
        val peak = AtomicInteger()
        val completed = mutableListOf<Int>()
        assertEquals(0, orderedFirstNotNull((0..9).toList(), 2) { value, _ ->
            val count = active.incrementAndGet()
            peak.updateAndGet { maxOf(it, count) }
            try {
                delay(if (value == 0) 40 else 10_000)
                completed += value
                value
            } finally { active.decrementAndGet() }
        })
        assertEquals(listOf(0), completed)
        assertTrue(peak.get() <= 2)
        assertEquals(0, active.get())
    }
    @Test fun fastMissReleasesThirdWithoutWaitingForStagger() = runBlocking {
        val thirdStarted = CompletableDeferred<Unit>()
        val winner = withTimeout(2000) {
            orderedFirstNotNull(listOf(0, 1, 2), 3, thirdDelayMs = 60000) { value, _ ->
                when (value) {
                    0 -> { thirdStarted.await(); value }
                    1 -> null
                    else -> { thirdStarted.complete(Unit); value }
                }
            }
        }
        assertEquals(0, winner)
    }

    @Test fun readySecondSuppressesThirdWhileFirstStillHasPriority() = runBlocking {
        val done = CompletableDeferred<Unit>()
        val winner = orderedFirstNotNull(listOf(0, 1, 2), 3, thirdDelayMs = 60000) { value, _ ->
            when (value) {
                0 -> { done.await(); yield(); null }
                1 -> { done.complete(Unit); value }
                else -> error("third would be wasted")
            }
        }
        assertEquals(1, winner)
    }

    @Test fun allMissesRemainAMiss() = runBlocking {
        assertNull(orderedFirstNotNull(listOf(1, 2), 2) { _, _ -> null as String? })
    }
}
