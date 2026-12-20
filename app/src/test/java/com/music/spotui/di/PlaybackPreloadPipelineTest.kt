package com.music.spotui.di

import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.atomic.AtomicInteger

class PlaybackPreloadPipelineTest {
    @Test fun interruptedMiddleTrackResumesAfterLaterPrefixWithoutResolvingAgain() = runBlocking {
        val pipeline = PlaybackPreloadPipeline()
        val events = mutableListOf<String>()
        val middleStarted = CompletableDeferred<Unit>()
        val laterWaiting = CompletableDeferred<Unit>()
        var attempts = 0
        withTimeout(1_000) {
            val middle = launch {
                pipeline.prepare(resolve = { events += "resolve"; "middle" }, completeCache = {
                    if (++attempts == 1) {
                        middleStarted.complete(Unit)
                        laterWaiting.await()
                        assertTrue(pipeline.prefixWaiting)
                        PreloadWrite.YIELDED
                    } else {
                        events += "completed"
                        PreloadWrite.DONE
                    }
                }, cache = { events += "prefix" })
            }
            middleStarted.await()
            pipeline.prepare(resolve = { "later" }, onResolved = { laterWaiting.complete(Unit) }) {
                events += it
            }
            middle.join()
        }
        assertEquals(listOf("resolve", "prefix", "later", "completed"), events)
    }

    @Test fun retriesStopOnSuccessOrRemovalAndAreBounded() = runBlocking {
        suspend fun attempts(limit: Int, removed: Boolean): Int {
            var count = 0
            PlaybackPreloadPipeline().prepare(resolve = { "url" },
                beforeCompleteCache = { !removed || count == 0 },
                completeCache = { if (++count == limit) PreloadWrite.DONE else PreloadWrite.RETRY },
                cache = {})
            return count
        }
        assertEquals(2, attempts(2, false))
        assertEquals(1, attempts(2, true))
        assertEquals(3, attempts(10, false))
    }

    @Test fun transientResolutionMissReleasesNextTrackAndRetriesOnce() = runBlocking {
        var attempts = 0
        var notifications = 0
        var cached = false
        PlaybackPreloadPipeline().prepare(resolve = { if (++attempts == 1) null else "audio" },
            retryResolution = { true }, onResolved = { notifications++ }, cache = { cached = true })
        assertTrue(cached)
        assertEquals(2, attempts)
        assertEquals(1, notifications)
    }

    @Test fun cancellingPrefixesReleasesPriority() = runBlocking {
        val pipeline = PlaybackPreloadPipeline()
        val first = launch(start = CoroutineStart.UNDISPATCHED) {
            pipeline.prepare(resolve = { "first" }) { awaitCancellation() }
        }
        val next = launch(start = CoroutineStart.UNDISPATCHED) {
            pipeline.prepare(resolve = { "second" }) { awaitCancellation() }
        }
        assertTrue(pipeline.prefixWaiting)
        next.cancelAndJoin()
        assertTrue(pipeline.prefixWaiting)
        first.cancelAndJoin()
        assertFalse(pipeline.prefixWaiting)
    }

    @Test fun signalsResolutionBeforeDownloadingAudio() = runBlocking {
        val pipeline = PlaybackPreloadPipeline()
        val resolved = CompletableDeferred<Unit>()
        val writing = CompletableDeferred<Unit>()
        val work = launch {
            pipeline.prepare(resolve = { "first" }, onResolved = { resolved.complete(Unit) }) {
                writing.complete(Unit)
                awaitCancellation()
            }
        }
        try {
            withTimeout(1_000) {
                writing.await()
                resolved.await()
            }
        } finally {
            work.cancelAndJoin()
        }
    }

    @Test fun waitingForFullDownloadHeadroomDoesNotBlockTheNextPlayablePrefix() = runBlocking {
        val pipeline = PlaybackPreloadPipeline()
        val waiting = CompletableDeferred<Unit>()
        val first = launch {
            pipeline.prepare(resolve = { "first" }, beforeCompleteCache = { waiting.complete(Unit); awaitCancellation() },
                completeCache = { error("Must wait for headroom") }, cache = { })
        }
        waiting.await()
        try {
            var prefix = false
            withTimeout(1000) { pipeline.prepare(resolve = { "next" }, cache = { prefix = true }) }
            assertTrue(prefix)
        } finally { first.cancelAndJoin() }
    }

    @Test fun aSkipCanCancelTheFullDownloadAfterItsPlayablePrefixWasCommitted() = runBlocking {
        val pipeline = PlaybackPreloadPipeline()
        val prefix = CompletableDeferred<Unit>(); var prefixSaved = false; var fullStarted = false
        val request = launch {
            pipeline.prepare(resolve = { "chosen stream" }, completeCache = { fullStarted = true; awaitCancellation() },
                cache = { prefixSaved = true; prefix.complete(Unit) })
        }
        prefix.await(); request.cancelAndJoin()
        assertTrue(prefixSaved); assertFalse(fullStarted)
    }
    @Test fun theNextPrefixGetsAChanceBeforeThePreviousFullFileDownload() = runBlocking {
        val pipeline = PlaybackPreloadPipeline()
        val firstReady = CompletableDeferred<Unit>(); var nextReady = false
        val first = launch { pipeline.prepare(resolve = { "first" }, completeCache = { awaitCancellation() }, cache = { firstReady.complete(Unit) }) }
        firstReady.await()
        try {
            withTimeout(1000) { pipeline.prepare(resolve = { "second" }, cache = { nextReady = true }) }
            assertTrue(nextReady)
        } finally { first.cancelAndJoin() }
    }
    @Test fun nextRecordingResolvesBeforePreviousAudioDownloadFinishes() = runBlocking {
        val pipeline = PlaybackPreloadPipeline()
        val writing = CompletableDeferred<Unit>()
        val finishWrite = CompletableDeferred<Unit>()
        val nextResolved = CompletableDeferred<Unit>()
        val cached = mutableListOf<String>()
        val first = async {
            pipeline.prepare({ "selected-first" }) {
                writing.complete(Unit); finishWrite.await(); cached += it
            }
        }
        writing.await()
        val second = async {
            pipeline.prepare({ nextResolved.complete(Unit); "selected-second" }) { cached += it }
        }
        try {
            withTimeout(1000) { nextResolved.await() }
            assertTrue(cached.isEmpty())
            finishWrite.complete(Unit)
            first.await(); second.await()
            assertEquals(listOf("selected-first", "selected-second"), cached)
        } finally { first.cancel(); second.cancel(); finishWrite.complete(Unit) }
    }

    @Test fun resolutionAndDownloadConcurrencyRemainBounded() = runBlocking {
        val pipeline = PlaybackPreloadPipeline()
        val resolving = AtomicInteger(); val writing = AtomicInteger()
        val peakResolutions = AtomicInteger(); val peakWrites = AtomicInteger()
        val cached = mutableListOf<Int>()
        (1..5).map { value -> async {
            pipeline.prepare({
                peakResolutions.updateAndGet { maxOf(it, resolving.incrementAndGet()) }
                try { delay(5); value } finally { resolving.decrementAndGet() }
            }) {
                peakWrites.updateAndGet { maxOf(it, writing.incrementAndGet()) }
                try { delay(10); cached += it } finally { writing.decrementAndGet() }
            }
        } }.awaitAll()
        assertEquals(1, peakResolutions.get()); assertEquals(1, peakWrites.get())
        assertEquals((1..5).toList(), cached)
    }

    @Test fun skippingCancelsTheOldWriterWithoutDiscardingNextResolvedSource() = runBlocking {
        val pipeline = PlaybackPreloadPipeline()
        val writing = CompletableDeferred<Unit>(); val resolvedNext = CompletableDeferred<Unit>()
        val old = launch { pipeline.prepare({ "old" }) { writing.complete(Unit); awaitCancellation() } }
        writing.await()
        val next = async { var cached = ""; pipeline.prepare({ resolvedNext.complete(Unit); "next" }) { cached = it }; cached }
        resolvedNext.await(); old.cancelAndJoin()
        assertEquals("next", withTimeout(1000) { next.await() })
    }

    @Test fun aMissNeverStartsAnAudioDownload() = runBlocking {
        PlaybackPreloadPipeline().prepare<String>({ null }) { error("A miss cannot be cached") }
    }
}
