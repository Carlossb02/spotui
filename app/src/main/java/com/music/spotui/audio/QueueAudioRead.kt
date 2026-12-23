package com.music.spotui.audio

import java.io.EOFException
import java.io.InterruptedIOException

/** Consume the playback source without a decoder. Closing it commits its last cache span. */
internal class QueueAudioRead {
    @Volatile private var cancelled = false
    fun cancel() { cancelled = true }

    fun drain(length: Long, read: (ByteArray, Int) -> Int, progress: (Long) -> Unit): Long {
        val buffer = ByteArray(64 * 1024)
        val limit = minOf(length.takeIf { it > 0 } ?: Long.MAX_VALUE, QueuePreloadPolicy.MAX_TRACK_BYTES)
        var received = 0L
        while (received < limit) {
            if (cancelled || Thread.currentThread().isInterrupted) throw InterruptedIOException()
            val n = read(buffer, minOf(buffer.size.toLong(), limit - received).toInt())
            if (n <= 0) {
                if (n == 0 || received == 0L || length > 0) throw EOFException("Incomplete audio")
                break
            }
            received += n
            progress(received)
        }
        return received
    }
}
