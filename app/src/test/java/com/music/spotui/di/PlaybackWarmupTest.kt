package com.music.spotui.di

import com.music.spotui.util.SharedWork
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Test

class PlaybackWarmupTest {
    @Test fun rankingCanAdvanceWithStreamPreparationAlreadyInProgress() = runBlocking {
        withTimeout(3_000) {
            val transport = SharedWork<String, String>(this)
            val requested = CompletableDeferred<String>()
            val finishPreparation = CompletableDeferred<Unit>()
            val fasterCompleted = CompletableDeferred<Unit>()
            val warmup = PlaybackWarmup<String>(this) { id ->
                transport.await(id) {
                    requested.complete(id)
                    finishPreparation.await()
                    "audio:$id"
                }
            }

            warmup.start("first-ranked")
            assertEquals("first-ranked", requested.await())

            val winner = async(start = CoroutineStart.UNDISPATCHED) {
                orderedFirstNotNull(listOf("first-ranked", "faster"), parallelism = 2) { id, _ ->
                    transport.await(id) {
                        check(id == "faster") { "Prepared transport must be shared, not started again" }
                        "audio:$id".also { fasterCompleted.complete(Unit) }
                    }
                }
            }
            fasterCompleted.await()
            assertFalse(winner.isCompleted)
            finishPreparation.complete(Unit)
            assertEquals("audio:first-ranked", winner.await())
            warmup.close()
        }
    }

    @Test fun tentativelyPreparedAudioLosesItsJobWhenExcludedByFinalRanking() = runBlocking {
        withTimeout(3_000) {
            val started = CompletableDeferred<Unit>()
            val cancelled = CompletableDeferred<Unit>()
            val warmup = PlaybackWarmup<String>(this) {
                started.complete(Unit)
                try {
                    awaitCancellation()
                } finally {
                    cancelled.complete(Unit)
                }
            }
            warmup.start("discarded")
            started.await()
            warmup.retain(listOf("winner"))
            cancelled.await()
        }
    }
}
