package com.music.spotui.di

import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.atomic.AtomicInteger

class PlaybackPreloadPipelineTest {
    @org.junit.Test fun cooldownRespectsShortTracksAndUnknownDurations() {
        for ((duration, expected) in listOf(null to 30000L, 0L to 30000L, 9000L to 9000L, 180000L to 30000L))
            org.junit.Assert.assertEquals(expected, PreloadTurn.cooldown(duration))
    }

    @Test fun renewImmediatelyOnceThenBackOff() = runBlocking {
        var requests = 0
        val delays = mutableListOf<Long>()
        PlaybackPreloadPipeline { delays += it }.prepare(
            resolve = { ++requests }, keepPending = { requests < 3 }
        ) { PreloadWrite.RENEW }
        assertEquals(3, requests)
        assertEquals(listOf(0L, 2000L), delays)
    }

    @Test fun approachingEndWakesNextSongWithoutRestartingIt() = runBlocking {
        val turn = PreloadTurn()
        assertEquals(30000L, turn.retryDelay(30000, false))
        assertEquals(6000L, turn.retryDelay(30000, true))
        val sleeping = launch(start = CoroutineStart.UNDISPATCHED) { turn.waitForRetry(30000) }
        assertFalse(sleeping.isCompleted)
        turn.expedite()
        withTimeout(1000) { sleeping.join() }
        assertEquals(2000L, turn.retryDelay(30000, true))
    }

    @Test fun pendingLookupKeepsRetryingWithCappedBackoffAndReleasesQueue() = runBlocking {
        val delays = mutableListOf<Long>()
        val first = PreloadTurn()
        val pipeline = PlaybackPreloadPipeline { ms ->
            assertTrue(first.released.isCompleted)
            delays += ms
            yield()
        }
        var lookups = 0
        val writes = mutableListOf<Int>()
        withTimeout(2000) {
            val a = launch(start = CoroutineStart.UNDISPATCHED) {
                pipeline.prepare(resolve = { if (++lookups <= 7) null else 1 },
                    turn = first, keepPending = { true }) {
                    writes += it
                    PreloadWrite.DONE
                }
            }
            pipeline.prepare(resolve = { 2 }, earlier = listOf(first)) {
                writes += it
                PreloadWrite.DONE
            }
            a.join()
        }
        assertEquals(listOf(2, 1), writes)
        assertEquals(listOf(2000L, 4000L, 8000L, 16000L, 30000L, 30000L, 30000L), delays)
    }

    @Test fun rejectedUrlIsResolvedAgainBeforeAnotherWrite() = runBlocking {
        var requests = 0
        val writes = mutableListOf<Int>()
        PlaybackPreloadPipeline { yield() }.prepare(resolve = { ++requests },
            keepPending = { requests < 3 }) {
            writes += it
            if (it == 1) PreloadWrite.RENEW else PreloadWrite.DONE
        }
        assertEquals(listOf(1, 2), writes)
    }

    @Test fun failedWritesRetryAfterQuickBudgetButStopWhenRemoved() = runBlocking {
        var active = true
        var writes = 0
        var lookups = 0
        PlaybackPreloadPipeline { if (lookups == 2) active = false }.prepare(
            resolve = { ++lookups }, keepPending = { active }) {
            writes++
            if (it == 1) PreloadWrite.RETRY else PreloadWrite.RENEW
        }
        assertEquals(4, writes)
        assertEquals(2, lookups)
    }

    @Test fun reversedSchedulingAndReadyMiddleSlotCannotBypassFirst() = runBlocking {
        val pipeline = PlaybackPreloadPipeline()
        val turns = List(3) { PreloadTurn() }
        val events = mutableListOf<String>()
        val gate = CompletableDeferred<Unit>()
        val lastResolved = CompletableDeferred<Unit>()
        withTimeout(2000) {
            turns[1].finish() // already on disk
            val jobs = listOf(2, 0).map { i ->
                launch(start = CoroutineStart.UNDISPATCHED) {
                    pipeline.prepare(resolve = {
                        events += "resolve" + i
                        if (i == 2) lastResolved.complete(Unit)
                        i
                    }, turn = turns[i], earlier = turns.take(i),
                        beforeCompleteCache = { if (i == 0) gate.await(); true }) {
                        events += "write" + it
                        PreloadWrite.DONE
                    }
                }
            }
            lastResolved.await()
            assertEquals(listOf("resolve0", "resolve2"), events)
            gate.complete(Unit)
            jobs.joinAll()
        }
        assertEquals(listOf("resolve0", "resolve2", "write0", "write2"), events)
    }

    @Test fun shortFailureKeepsPriorityButRepeatedFailureLetsNextTrackProceed() = runBlocking {
        val pipeline = PlaybackPreloadPipeline()
        val first = PreloadTurn()
        val events = mutableListOf<Int>()
        withTimeout(3000) {
            val a = launch {
                pipeline.prepare(resolve = { 1 }, turn = first) {
                    events += it
                    if (events.count { n -> n == 1 } < 3) PreloadWrite.RETRY else PreloadWrite.DONE
                }
            }
            pipeline.prepare(resolve = { 2 }, earlier = listOf(first)) {
                events += it
                PreloadWrite.DONE
            }
            a.join()
        }
        assertEquals(listOf(1, 1, 2, 1), events)
    }

    @Test fun cancelledPredecessorCannotStrandNextTrack() = runBlocking {
        val pipeline = PlaybackPreloadPipeline()
        val first = PreloadTurn()
        val a = launch(start = CoroutineStart.UNDISPATCHED) {
            pipeline.prepare(resolve = { 1 }, turn = first) { awaitCancellation() }
        }
        val next = async(start = CoroutineStart.UNDISPATCHED) {
            pipeline.prepare(resolve = { 2 }, earlier = listOf(first)) { PreloadWrite.DONE }
        }
        assertFalse(next.isCompleted)
        a.cancelAndJoin()
        withTimeout(1000) { next.await() }
    }

    @Test fun middleTrackKeepsWriterWhenThirdResolves() = runBlocking {
        val pipeline = PlaybackPreloadPipeline()
        val progress = mutableListOf<Int>()
        val middleStarted = CompletableDeferred<Unit>()
        val thirdResolved = CompletableDeferred<Unit>()
        withTimeout(1_000) {
            val middle = launch {
                pipeline.prepare(resolve = { "middle" }) {
                    progress += 16
                    middleStarted.complete(Unit)
                    thirdResolved.await()
                    progress += 100
                    PreloadWrite.DONE
                }
            }
            middleStarted.await()
            pipeline.prepare(resolve = { "third" }, onResolved = { thirdResolved.complete(Unit) }) {
                assertEquals(listOf(16, 100), progress)
                PreloadWrite.DONE
            }
            middle.join()
        }
        assertEquals(listOf(16, 100), progress)
    }

    @Test fun retriesStopOnSuccessOrRemovalAndAreBounded() = runBlocking {
        suspend fun attempts(limit: Int, removed: Boolean): Int {
            var count = 0
            PlaybackPreloadPipeline().prepare(resolve = { "url" },
                beforeCompleteCache = { !removed || count == 0 },
                cache = { if (++count == limit) PreloadWrite.DONE else PreloadWrite.RETRY })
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
            retryResolution = { true }, onResolved = { notifications++ }, cache = { cached = true; PreloadWrite.DONE })
        assertTrue(cached)
        assertEquals(2, attempts)
        assertEquals(1, notifications)
    }

    @Test fun cancellingWaitingTrackReleasesWriterForNextSong() = runBlocking {
        val pipeline = PlaybackPreloadPipeline()
        val first = launch(start = CoroutineStart.UNDISPATCHED) {
            pipeline.prepare(resolve = { "first" }) { awaitCancellation() }
        }
        val next = launch(start = CoroutineStart.UNDISPATCHED) {
            pipeline.prepare(resolve = { "second" }) { error("Cancelled writer ran") }
        }
        next.cancelAndJoin()
        first.cancelAndJoin()
        withTimeout(1000) { pipeline.prepare(resolve = { "third" }) { PreloadWrite.DONE } }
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

    @Test fun skipWhileWaitingForHeadroomDoesNotStartWrite() = runBlocking {
        val pipeline = PlaybackPreloadPipeline()
        val waiting = CompletableDeferred<Unit>()
        val first = launch {
            pipeline.prepare(resolve = { "first" },
                beforeCompleteCache = { waiting.complete(Unit); awaitCancellation() },
                cache = { error("Must wait for headroom") })
        }
        waiting.await()
        withTimeout(1000) { pipeline.prepare(resolve = { "next" }) { PreloadWrite.DONE } }
        first.cancelAndJoin()
    }

    @Test fun nextRecordingResolvesBeforePreviousAudioDownloadFinishes() = runBlocking {
        val pipeline = PlaybackPreloadPipeline()
        val writing = CompletableDeferred<Unit>()
        val finishWrite = CompletableDeferred<Unit>()
        val nextResolved = CompletableDeferred<Unit>()
        val cached = mutableListOf<String>()
        val first = async {
            pipeline.prepare({ "selected-first" }) {
                writing.complete(Unit); finishWrite.await(); cached += it; PreloadWrite.DONE
            }
        }
        writing.await()
        val second = async {
            pipeline.prepare({ nextResolved.complete(Unit); "selected-second" }) { cached += it; PreloadWrite.DONE }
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
                try { delay(10); cached += it; PreloadWrite.DONE } finally { writing.decrementAndGet() }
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
        val next = async { var cached = ""; pipeline.prepare({ resolvedNext.complete(Unit); "next" }) { cached = it; PreloadWrite.DONE }; cached }
        resolvedNext.await(); old.cancelAndJoin()
        assertEquals("next", withTimeout(1000) { next.await() })
    }

    @Test fun aMissNeverStartsAnAudioDownload() = runBlocking {
        PlaybackPreloadPipeline().prepare<String>({ null }) { error("A miss cannot be cached") }
    }
    @Test fun stalledNextTrackCanRecoverWhileLaterWriterIsBusy() = runBlocking {
        val followerStarted = CompletableDeferred<Unit>()
        val pipeline = PlaybackPreloadPipeline { followerStarted.await() }
        val head = PreloadTurn()
        var attempts = 0
        withTimeout(2000) {
            val first = launch(start = CoroutineStart.UNDISPATCHED) {
                pipeline.prepare(resolve = { ++attempts }, turn = head,
                    nextInQueue = { true }, keepPending = { true }) {
                    if (it == 1) PreloadWrite.RENEW else PreloadWrite.DONE
                }
            }
            val later = launch {
                pipeline.prepare(resolve = { 3 }, earlier = listOf(head)) {
                    followerStarted.complete(Unit)
                    awaitCancellation()
                }
            }
            first.join()
            later.cancelAndJoin()
        }
        assertEquals(2, attempts)
    }

    @Test fun delayedLaterLookupCannotStarveImmediateSuccessor() = runBlocking {
        val lookup = CompletableDeferred<Unit>()
        val pipeline = PlaybackPreloadPipeline { lookup.await() }
        var attempts = 0
        withTimeout(2000) {
            val first = launch(start = CoroutineStart.UNDISPATCHED) {
                pipeline.prepare(resolve = { if (++attempts == 1) null else "audio" },
                    nextInQueue = { true }, keepPending = { true }) { PreloadWrite.DONE }
            }
            val later = launch {
                pipeline.prepare<String>(resolve = { lookup.complete(Unit); awaitCancellation() }) { PreloadWrite.DONE }
            }
            first.join()
            later.cancelAndJoin()
        }
        assertEquals(2, attempts)
    }

    @Test fun renewOnlyAfterTwoEmptyNetworkFailuresOnSameUrl() {
        val reads = EmptyPreloadReads()
        val timeout = java.net.SocketTimeoutException()
        assertFalse(reads.shouldRenew("a", 0, timeout, true))
        assertFalse(reads.shouldRenew("b", 0, timeout, true))
        assertTrue(reads.shouldRenew("b", 0, timeout, true))
        repeat(2) {
            assertFalse(reads.shouldRenew("a", 0, timeout, false))
            assertFalse(reads.shouldRenew("a", 0, java.io.InterruptedIOException(), true))
            assertFalse(reads.shouldRenew("a", 128, timeout, true))
        }
    }
}
