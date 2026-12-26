package com.music.spotui.audio

import java.io.EOFException
import java.io.IOException
import java.net.SocketException
import java.net.SocketTimeoutException
import org.junit.Assert.*
import org.junit.Test

class StreamReadRecoveryTest {
    @Test fun failedReopenKeepsOffsetAndConsumesTheSameBudget() {
        val read = StreamReadRecovery(4096)
        read.consumed(1234)
        val offsets = mutableListOf<Long>()
        read.resumeAfter(SocketException()) {
            offsets.add(it)
            if (offsets.size == 1) throw SocketTimeoutException()
        }
        read.consumed(100)
        read.resumeAfter(EOFException()) { offsets.add(it) }
        assertEquals(listOf(1234L, 1234L, 1334L), offsets)
        assertFalse(read.retry(SocketException(), true))
    }

    @Test fun deniedReopenStopsImmediatelyAndPreservesTheHttpFailure() {
        val failure = IOException("403")
        var count = 0
        val error = runCatching {
            StreamReadRecovery(4096).resumeAfter(SocketException()) {
                count++
                throw failure
            }
        }.exceptionOrNull()
        assertSame(failure, error)
        assertEquals(1, count)
    }

    @Test fun reconnectsOnlyAtTheFirstUnreadByte() {
        val read = StreamReadRecovery(1000)
        read.consumed(300)
        assertTrue(read.retry(IOException(SocketException("reset")), true))
        assertEquals(300L, read.received)
        read.consumed(550)
        assertTrue(read.truncated)
        assertTrue(read.retry(EOFException(), true))
        assertEquals(850L, read.received)
        read.consumed(150)
        assertFalse(read.truncated)
        assertFalse(read.retry(SocketTimeoutException(), true))
    }

    @Test fun limitsReconnectsAndLeavesUnknownLengthEofAlone() {
        val read = StreamReadRecovery(-1)
        assertFalse(read.truncated)
        assertFalse(read.retry(SocketException(), false))
        assertFalse(read.retry(IOException("forbidden"), true))
        repeat(3) { assertTrue(read.retry(SocketTimeoutException(), true)) }
        assertFalse(read.retry(SocketTimeoutException(), true))
    }

    @Test fun progressIsScopedToTheSelectedTrackAndKeepsExplicitResumePoints() {
        fun position(selected: String, loading: Boolean, pending: Long? = null) =
            PlaybackLoadingPolicy.displayPosition(selected, "next", "previous", loading, 157000L, pending)
        assertEquals(0L, position("next", true))
        assertEquals(0L, position("next", false))
        assertEquals(0L, position("previous", false))
        assertEquals(55000L, position("next", true, 55000L))
        assertEquals(11000L, PlaybackLoadingPolicy.displayPosition("next", "next", "next", false, 11000L, null))
    }

    @Test fun staleEndsCannotSkipTheSelectedSongEvenAfterResolutionHasFailed() {
        fun end(observed: Long = 2L, loaded: String = "B", visible: String = "B",
                wants: Boolean = true, resolving: Boolean = false, ended: Boolean = true) =
            PlaybackLoadingPolicy.ownsEnd(observed, 2L, loaded, "B", visible, wants, resolving, ended)
        assertFalse(end(loaded = "A", resolving = true))
        assertFalse(end(loaded = "A", wants = false))
        assertFalse(end(loaded = "A"))
        assertFalse(end(observed = 1L))
        assertFalse(end(visible = "C"))
        assertFalse(end(wants = false))
        assertFalse(end(ended = false))
        assertTrue(end())
    }

    @Test fun prematureEndCanReopenMusicButANaturalEndAdvances() {
        assertTrue(PlaybackLoadingPolicy.prematureMusicEnd(0, -1))
        assertTrue(PlaybackLoadingPolicy.prematureMusicEnd(0, 180000))
        assertTrue(PlaybackLoadingPolicy.prematureMusicEnd(75000, 180000))
        assertFalse(PlaybackLoadingPolicy.prematureMusicEnd(179900, 180000))
        assertFalse(PlaybackLoadingPolicy.prematureMusicEnd(180000, 180000))
        assertFalse(PlaybackLoadingPolicy.prematureMusicEnd(15000, -1))
    }

    @Test fun transientStartupAndMidTrackFailuresUseTheSameUrlOnce() {
        fun retry(code: Int, http: Int? = null, attempt: Int = 0, pos: Long = 1200, remote: Boolean = true) =
            PlaybackLoadingPolicy.retrySameSource(attempt, pos, remote, http, code)
        assertTrue(retry(2002))
        assertTrue(retry(2004, 503))
        assertFalse(retry(2002, attempt = 1))
        assertTrue(retry(2001, pos = 0))
        assertFalse(retry(2001, pos = 0, attempt = 1))
        assertFalse(retry(2001, 403, pos = 0))
        assertFalse(retry(2002, remote = false))
        assertFalse(retry(3001))
        for (status in listOf(403,404,410,416)) assertFalse(retry(2000, status))
    }

    @Test fun writersYieldBeforeTheCurrentTrackStallsUnlessFullyBuffered() {
        assertTrue(PlaybackLoadingPolicy.lowReserve(35000, 38000, 190000))
        assertTrue(PlaybackLoadingPolicy.lowReserve(35000, 38000, -1))
        assertFalse(PlaybackLoadingPolicy.lowReserve(35000, 38000, 38000))
        assertFalse(PlaybackLoadingPolicy.lowReserve(35000, 65000, 190000))
    }
}
