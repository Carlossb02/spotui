package com.music.spotui.di

import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.ConcurrentHashMap

class MusicSearchBrokerTest {
    @Test fun onlyIdenticalObjectsInTheSameOrderCanReuseAnEvaluation() {
        data class Hit(val id: String, val explicit: Boolean)
        val a = Hit("a", true)
        val b = Hit("b", false)
        val first = listOf(a, b)
        assertTrue(sameSearchHits(first, listOf(a, b)))
        assertFalse(sameSearchHits(first, listOf(b, a)))
        assertFalse(sameSearchHits(first, listOf(a)))
        assertFalse(sameSearchHits(first, listOf(a, b.copy())))
        assertFalse(sameSearchHits(first, listOf(a, b.copy(explicit = true))))
    }

    private val request = SearchRequest("Title Artist", "song", 1, 0)

    @Test fun queueAndPlaybackSharePositiveSearchHitsOnlyUntilTheNextPlay() = runBlocking {
        val rounds = QueueSearchRounds<String>()
        val broker = MusicSearchBroker<String>(this)
        val variants = listOf(request, request.copy(text = "Artist Title"), request.copy(filter = "video"))
        var calls = 0
        suspend fun runPlan(round: SearchRound<String>) = variants.map { key ->
            broker.search(key, true, round) { calls++; listOf(key.text, key.filter) }
        }
        val original = runPlan(rounds.preload("one"))
        repeat(3) { assertEquals(original, runPlan(rounds.preload("one"))) }
        assertEquals(original, runPlan(rounds.take("one")))
        assertEquals(3, calls)
        assertEquals(original, runPlan(rounds.take("one")))
        assertEquals(6, calls)
        runPlan(rounds.preload("two"))
        rounds.retain(setOf("other"))
        assertTrue(rounds.take("two").isEmpty())
        runPlan(rounds.preload("edited"))
        rounds.remove("edited")
        assertTrue(rounds.take("edited").isEmpty())
        runPlan(rounds.preload("cleared"))
        rounds.clear()
        assertTrue(rounds.take("cleared").isEmpty())
    }

    @Test fun aFailedVariantCanRecoverWithoutRepeatingSuccessfulOnes() = runBlocking {
        val rounds = QueueSearchRounds<String>()
        val broker = MusicSearchBroker<String>(this)
        val video = request.copy(filter = "video")
        val queue = rounds.preload("one")
        broker.search(request, false, queue) { listOf("song") }
        broker.search(video, false, queue) { emptyList() }
        val active = rounds.take("one")
        assertEquals(listOf("song"), broker.search(request, true, active) { error("duplicate") })
        assertEquals(listOf("video"), broker.search(video, true, active) { listOf("video") })
        assertEquals(listOf("new"), broker.search(video.copy(session = 2), true, active) { listOf("new") })
    }

    @Test fun repeatedStagesKeepEveryCandidateAndTheSameFirstPlayableRecording() = runBlocking {
        val variants = listOf(request, request.copy(text = "Artist Title"),
            request.copy(text = "Title Artist explicit"), request.copy(text = "Title Artist official audio"),
            request.copy(filter = "video"), request.copy(text = "Title Artist uncensored"))
        val responses = variants.mapIndexed { i, key -> key to listOf("common", "id" + i, "extra" + i) }.toMap()
        val plan = variants + variants.reversed() + variants
        for (fresh in listOf(false, true)) {
            val broker = MusicSearchBroker<String>(this)
            val memo = if (fresh) ConcurrentHashMap<SearchRequest, List<String>>() else null
            var calls = 0
            val actual = plan.map { key -> broker.search(key, true, memo) {
                calls++
                responses.getValue(key)
            } }
            val baseline = plan.map { responses.getValue(it) }
            assertEquals(baseline, actual)
            assertEquals(variants.size, calls)
            // Exclusions and priorities are applied after sharing, separately for each caller.
            val candidates = baseline.flatten().distinct()
            for (start in candidates.indices) {
                val excluded = candidates.take(start).toSet()
                val remaining = actual.flatten().distinct().filterNot { it in excluded }
                assertEquals(candidates.drop(start), remaining)
                assertEquals(candidates[start], orderedFirstNotNull(remaining, 2) { id, _ -> id })
            }
        }
    }

    @Test fun exhaustedFreshHitsGetAnotherChance() = runBlocking {
        val broker = MusicSearchBroker<String>(this)
        val memo = ConcurrentHashMap<SearchRequest, List<String>>()
        broker.search(request, true, memo) { listOf("rejected") }
        val next = broker.search(request, true, memo, exhausted = { hits ->
            hits.all { it == "rejected" }
        }) { listOf("new") }
        assertEquals(listOf("new"), next)
    }

    @Test fun editionDurationAndVocalChecksStillReachVideoVariant() = runBlocking {
        data class Hit(val title: String, val seconds: Long = 212, val explicit: Boolean = false)
        val original = Hit("Title", explicit = true)
        val variants = linkedMapOf(
            request to listOf(Hit("Title (Clean Version)"), Hit("Title (Karaoke)")),
            request.copy(text = "Artist Title") to listOf(Hit("Title", 295, true)),
            request.copy(filter = "video") to listOf(Hit("Title"), original)
        )
        val vocals = RecordingSelectionPolicy.VocalVersions("Title", null)
        fun select(raw: List<Hit>) = ContentEditionPolicy.preferred(raw.filter {
            !vocals.rejects(it.title, null, "Artist") &&
                RecordingSelectionPolicy.matchesAudioDuration(212000L, it.seconds * 1000)
        }) { ContentEditionPolicy.rank(true, it.explicit, it.title, null, "Title", null) }
        val baseline = select(variants.values.flatten())
        assertEquals(listOf(original), baseline)
        val broker = MusicSearchBroker<Hit>(this)
        val memo = ConcurrentHashMap<SearchRequest, List<Hit>>()
        repeat(2) {
            val hits = variants.flatMap { (key, response) -> broker.search(key, true, memo) { response } }
            assertEquals(baseline, select(hits))
        }
    }

    @Test fun freshRoundsSessionsAndCacheResetsNeverLeakResults() = runBlocking {
        val broker = MusicSearchBroker<Int>(this)
        var calls = 0
        suspend fun lookup(key: SearchRequest, fresh: Boolean = false) =
            broker.search(key, true, if (fresh) ConcurrentHashMap() else null) { listOf(++calls) }.single()
        assertEquals(1, lookup(request))
        assertEquals(2, lookup(request, true))
        assertEquals(3, lookup(request, true))
        assertEquals(1, lookup(request))
        assertEquals(4, lookup(request.copy(session = 2)))
        assertEquals(5, lookup(request.copy(epoch = 1)))
        broker.clear()
        assertEquals(6, lookup(request))
    }

    @Test fun missesAndFailuresDoNotPoisonTheNextAttempt() = runBlocking {
        val broker = MusicSearchBroker<String>(this)
        assertTrue(broker.search(request, true) { emptyList() }.isEmpty())
        assertEquals(listOf("found"), broker.search(request, true) { listOf("found") })
    }

    @Test fun interactiveJoinPromotesQueuedWorkWhileOtherPreloadIsBlocked() = runBlocking {
        withTimeout(2000) {
            val broker = MusicSearchBroker<String>(this)
            val release = CompletableDeferred<Unit>()
            val running = CompletableDeferred<Unit>()
            val first = async {
                broker.search(request, false) { running.complete(Unit); release.await(); listOf("first") }
            }
            running.await()
            val next = request.copy(text = "next")
            var calls = 0
            val second = async(start = CoroutineStart.UNDISPATCHED) {
                broker.search(next, false) { calls++; listOf("second") }
            }
            yield()
            assertFalse(second.isCompleted)
            val active = broker.search(next, true) { error("duplicate network request") }
            assertEquals(listOf("second"), active)
            assertEquals(active, second.await())
            assertEquals(1, calls)
            release.complete(Unit)
            first.await()
        }
        Unit
    }

    @Test fun playbackJoiningUpstreamPromotesAlreadyQueuedVariants() = runBlocking {
        withTimeout(2000) {
            val broker = MusicSearchBroker<String>(this)
            val running = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            val unrelated = launch {
                broker.search(request, false) { running.complete(Unit); release.await(); listOf("earlier") }
            }
            running.await()
            var playing = false
            val variant = async {
                broker.search(request.copy(filter = "video"), false, playing = { playing }) { listOf("video") }
            }
            yield()
            yield()
            assertFalse(variant.isCompleted)
            playing = true
            broker.playbackChanged()
            assertEquals(listOf("video"), variant.await())
            release.complete(Unit)
            unrelated.join()
        }
    }

    @Test fun joiningDuringBackgroundSpacingWakesTheSameRequest() = runBlocking {
        withTimeout(2000) {
            val broker = MusicSearchBroker<String>(this)
            val recovery = MusicSearchRecovery { 0L }
            recovery.search { listOf("earlier") }
            val waiting = CompletableDeferred<Unit>()
            val preload = async {
                broker.search(request, false) {
                    recovery.search(false, awaitPromotion = {
                        waiting.complete(Unit)
                        broker.awaitPromotion(request, false, 60000)
                    }) { listOf("ready") }
                }
            }
            waiting.await()
            val active = broker.search(request, true) { error("duplicate request") }
            assertEquals(listOf("ready"), active)
            assertEquals(active, preload.await())
        }
    }

    @Test fun cancelledPreloadDoesNotCancelPlaybackSharingItsResponse() = runBlocking {
        withTimeout(2000) {
            val broker = MusicSearchBroker<String>(this)
            val release = CompletableDeferred<Unit>()
            val running = CompletableDeferred<Unit>()
            val queued = launch { broker.search(request, false) {
                running.complete(Unit)
                release.await()
                listOf("song")
            } }
            running.await()
            val foreground = async(start = CoroutineStart.UNDISPATCHED) {
                broker.search(request, true) { error("unexpected second request") }
            }
            queued.cancelAndJoin()
            release.complete(Unit)
            assertEquals(listOf("song"), foreground.await())
        }
    }
}
