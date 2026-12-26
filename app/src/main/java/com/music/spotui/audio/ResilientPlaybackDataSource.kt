package com.music.spotui.audio

import android.net.Uri
import androidx.media3.common.C
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.TransferListener
import java.io.EOFException
import java.io.IOException

class ResilientPlaybackDataSourceFactory(
    private val upstreamFactory: DataSource.Factory,
) : DataSource.Factory {
    override fun createDataSource(): DataSource =
        ResilientPlaybackDataSource(upstreamFactory.createDataSource())
}

class ResilientPlaybackDataSource(
    private val upstream: DataSource,
) : DataSource {
    private var baseDataSpec: DataSpec? = null
    private var recovery = StreamReadRecovery(-1)
    private var networkAudio = false

    override fun addTransferListener(transferListener: TransferListener) {
        upstream.addTransferListener(transferListener)
    }

    override fun open(dataSpec: DataSpec): Long {
        baseDataSpec = dataSpec
        val length = upstream.open(dataSpec)
        networkAudio = dataSpec.key?.startsWith("spotui-yt-v3:") == true &&
            dataSpec.httpMethod == DataSpec.HTTP_METHOD_GET &&
            dataSpec.uri.host?.endsWith(".googlevideo.com") == true
        recovery = StreamReadRecovery(if (networkAudio && length >= 0) length else dataSpec.length)
        return length
    }

    override fun read(
        buffer: ByteArray,
        offset: Int,
        length: Int,
    ): Int {
        while (true) {
            try {
                val read = upstream.read(buffer, offset, length)
                if (networkAudio && read == C.RESULT_END_OF_INPUT && recovery.truncated) {
                    throw EOFException("Unexpected end of audio before declared length")
                }
                recovery.consumed(read)
                return read
            } catch (error: IOException) {
                val original = baseDataSpec ?: throw error
                fun reopen(position: Long) {
                    runCatching { upstream.close() }
                    if (Thread.currentThread().isInterrupted) throw error
                    upstream.open(original.subrange(position))
                }
                if (networkAudio) recovery.resumeAfter(error, ::reopen)
                else {
                    if (!recovery.retry(error, false)) throw error
                    reopen(recovery.received)
                }
            }
        }
    }

    override fun getUri(): Uri? = upstream.uri

    override fun getResponseHeaders(): Map<String, List<String>> = upstream.responseHeaders

    override fun close() {
        baseDataSpec = null
        networkAudio = false
        upstream.close()
    }
}
