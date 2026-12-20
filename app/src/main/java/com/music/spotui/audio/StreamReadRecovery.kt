package com.music.spotui.audio

import java.io.EOFException
import java.net.ProtocolException
import java.net.SocketException
import java.net.SocketTimeoutException

/** One budget per open. Retry the unread suffix, never a different recording. */
internal class StreamReadRecovery(private val expected: Long) {
    var received = 0L
        private set
    private var retries = 0

    fun consumed(count: Int) { if (count > 0) received += count }
    val truncated get() = expected >= 0 && received < expected

    fun retry(error: Throwable, networkAudio: Boolean): Boolean {
        if (Thread.currentThread().isInterrupted || retries >= 3 || expected >= 0 && !truncated) return false
        val transient = generateSequence(error) { it.cause }.any {
            when (it) {
                is EOFException -> networkAudio || it.message.orEmpty().contains("unexpected", true)
                is ProtocolException -> it.message.orEmpty().contains("unexpected end of stream", true)
                is SocketTimeoutException, is SocketException -> networkAudio
                else -> false
            }
        }
        if (transient) retries++
        return transient
    }
}
