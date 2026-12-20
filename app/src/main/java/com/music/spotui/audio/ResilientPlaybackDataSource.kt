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
    private val splitMusic: () -> Boolean = { false },
) : DataSource.Factory {
    override fun createDataSource(): DataSource =
        ResilientPlaybackDataSource(upstreamFactory.createDataSource(), splitMusic)
}

class ResilientPlaybackDataSource(
    private val upstream: DataSource,
    private val splitMusic: () -> Boolean = { false },
) : DataSource {
    private var baseDataSpec: DataSpec? = null
    private var recovery = StreamReadRecovery(-1)
    private var networkAudio = false
    private var boundary = -1L

    override fun addTransferListener(transferListener: TransferListener) {
        upstream.addTransferListener(transferListener)
    }

    override fun open(dataSpec: DataSpec): Long {
        baseDataSpec = dataSpec
        networkAudio = dataSpec.key?.startsWith("spotui-yt-v3:") == true &&
            dataSpec.httpMethod == DataSpec.HTTP_METHOD_GET &&
            dataSpec.uri.host?.endsWith(".googlevideo.com") == true
        boundary = -1L
        if (networkAudio && dataSpec.length == C.LENGTH_UNSET.toLong() && splitMusic()) {
            val size = dataSpec.uri.getQueryParameter("clen")?.toLongOrNull() ?: -1L
            val split = QueuePreloadPolicy.splitAt(size)
            if (split != null && dataSpec.position < split) {
                // A lengthless cache read locks the entire remaining file. Limit the
                // opening read so a cache writer can fetch the suffix concurrently.
                boundary = split - dataSpec.position
                try {
                    upstream.open(dataSpec.subrange(0, boundary))
                    recovery = StreamReadRecovery(size - dataSpec.position)
                    return size - dataSpec.position
                } catch (_: IOException) {
                    runCatching { upstream.close() }
                    boundary = -1L
                }
            }
        }
        val length = upstream.open(dataSpec)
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
                if (boundary >= 0 && recovery.received == boundary) {
                    boundary = -1L
                    upstream.close()
                    // Non-blocking CacheDataSource can continue online even if prefetch failed.
                    upstream.open(checkNotNull(baseDataSpec).subrange(recovery.received))
                }
                val read = upstream.read(buffer, offset, length)
                if (networkAudio && read == C.RESULT_END_OF_INPUT && recovery.truncated) {
                    throw EOFException("Unexpected end of audio before declared length")
                }
                recovery.consumed(read)
                return read
            } catch (error: IOException) {
                val original = baseDataSpec ?: throw error
                if (!recovery.retry(error, networkAudio)) throw error
                runCatching { upstream.close() }
                if (Thread.currentThread().isInterrupted) throw error
                boundary = -1L
                upstream.open(original.subrange(recovery.received))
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
