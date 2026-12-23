package com.music.spotui.audio

import java.io.EOFException
import java.io.InterruptedIOException
import org.junit.Assert.assertEquals
import org.junit.Test

class QueueAudioReadTest {
    @Test fun unknownLengthReadsThroughEof() {
        var remaining = 900_001
        var shown = 0L
        val total = QueueAudioRead().drain(-1, { _, n ->
            if (remaining == 0) -1 else minOf(remaining, n).also { remaining -= it }
        }) { shown = it }
        assertEquals(900_001L, total)
        assertEquals(total, shown)
    }

    @Test fun limitsReadToDeclaredSizeAndCacheBudget() {
        for (size in listOf(53L, QueuePreloadPolicy.MAX_TRACK_BYTES + 100)) {
            var requested = 0L
            val total = QueueAudioRead().drain(size, { _, n -> requested += n; n }) {}
            assertEquals(minOf(size, QueuePreloadPolicy.MAX_TRACK_BYTES), total)
            assertEquals(total, requested)
        }
    }

    @Test(expected = EOFException::class) fun emptyResponseIsNeverReady() {
        QueueAudioRead().drain(-1, { _, _ -> -1 }) {}
    }

    @Test(expected = EOFException::class) fun shortResponseRequiresRetry() {
        var first = true
        QueueAudioRead().drain(1000, { _, _ -> if (first) 160 else -1 }) { first = false }
    }

    @Test(expected = InterruptedIOException::class) fun yieldsToForegroundPlayback() {
        val reader = QueueAudioRead()
        reader.drain(1000, { _, _ -> 100 }) { reader.cancel() }
    }
}
