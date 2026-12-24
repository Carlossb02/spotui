package com.music.spotui.audio
import org.junit.Assert.*
import org.junit.Test
class QueuePreloadPolicyTest {
    @Test fun nextWriteHasReserveAndCannotBeOvertaken() {
        assertTrue(QueuePreloadPolicy.canWriteNext("a", "a", 35000, 10000, 120000))
        assertFalse(QueuePreloadPolicy.canWriteNext("a", "a", 34999, 10000, 120000))
        assertFalse(QueuePreloadPolicy.canWriteNext("b", "a", 35000, 10000, 120000))
        assertTrue(QueuePreloadPolicy.canWriteNext("a", "a", 19700, 10000, 20000))
    }

    @Test fun onlyExplicitMusicCdnRefusalsSkipTheDefaultTransportWait() {
        assertTrue(PlaybackLoadingPolicy.renewImmediately(true, "cdn.googlevideo.com", 403))
        assertFalse(PlaybackLoadingPolicy.renewImmediately(true, "cdn.googlevideo.com", 429))
        assertFalse(PlaybackLoadingPolicy.renewImmediately(false, "cdn.googlevideo.com", 403))
        assertFalse(PlaybackLoadingPolicy.renewImmediately(true, "other.test", 403))
    }

    @org.junit.Test fun onlyNextLinkCanOverlapCurrentDownloadWithReserve() {
        check(!QueuePreloadPolicy.canResolveNext("a", "a", 9000L, 2000L, 8000L))
        check(!QueuePreloadPolicy.canResolveNext("b", "a", 12000L, 2000L, 8000L))
        check(!QueuePreloadPolicy.canResolveNext(null, null, 12000L, 2000L, 8000L))
        check(QueuePreloadPolicy.canResolveNext("a", "a", 10000L, 2000L, 8000L))
    }

    @Test fun progressDoesNotRoundPartialAudioUpToComplete() {
        assertNull(QueuePreloadPolicy.percent(3000, -1))
        assertEquals(0, QueuePreloadPolicy.percent(-1, 2000))
        assertEquals(25, QueuePreloadPolicy.percent(500, 2000))
        assertEquals(99, QueuePreloadPolicy.percent(199999, 200000))
        assertEquals(100, QueuePreloadPolicy.percent(200001, 200000))
    }

    @Test fun musicWaitsForFullCoverageAtEveryQueueStage() {
        for (reserve in listOf(8_000L, 25_000L, 90_000L)) {
            assertFalse(QueuePreloadPolicy.canStartQueue(true, 200000, 0, 199999, reserve, false, false))
            assertTrue(QueuePreloadPolicy.canStartQueue(true, 200000, 0, 200000, reserve, false, false))
            assertTrue(QueuePreloadPolicy.canStartQueue(true, 200000, 0, 3000, reserve, true, false))
            assertFalse(QueuePreloadPolicy.canStartQueue(true, 200000, 100000, 200000, reserve, false, true))
        }
    }

    @Test fun localPodcastAndUnknownDurationKeepTheirReservePolicy() {
        assertTrue(QueuePreloadPolicy.canStartQueue(false, 3600000, 10000, 35000, 25000, false, false))
        assertFalse(QueuePreloadPolicy.canStartQueue(false, 3600000, 10000, 34000, 25000, false, false))
        assertTrue(QueuePreloadPolicy.canStartQueue(true, -1, 0, 25000, 25000, false, false))
    }

    @Test fun replacingReorderingAndAddingManualSongsRebuildsTheUpcomingWindow() {
        assertEquals(listOf("b", "c"), QueuePreloadPolicy.next(listOf("a", "b", "c"), 0, 2))
        assertEquals(listOf("manual", "c"), QueuePreloadPolicy.next(listOf("a", "manual", "c", "b"), 0, 2))
        assertEquals(listOf("b"), QueuePreloadPolicy.next(listOf("a", "c", "b"), 1, 2))
    }

    @Test fun windowUsesTheActualUpcomingOrderAndAvoidsDuplicateWork() {
        assertEquals(listOf("manual","next","last"),QueuePreloadPolicy.next(listOf("current","manual","next","next","last"),0,3))
        assertTrue(QueuePreloadPolicy.next(listOf("only"),0,3).isEmpty())
        assertTrue(QueuePreloadPolicy.next(listOf("a"),-1,3).isEmpty())
    }
    @Test fun fullKnownRecordingIsCachedWithABoundedPerTrackBudget() {
        assertEquals(6_000_000L,QueuePreloadPolicy.targetBytes(6_000_000,240_000,160_000))
        assertEquals(QueuePreloadPolicy.MAX_TRACK_BYTES,QueuePreloadPolicy.targetBytes(200_000_000,0,0))
        assertTrue(QueuePreloadPolicy.targetBytes(null,240_000,160_000)>4_000_000)
    }
}
