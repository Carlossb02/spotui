package com.music.spotui.audio

import android.net.Uri
import android.os.SystemClock
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.HttpDataSource
import androidx.media3.datasource.TransferListener
import java.io.IOException

/** Below SimpleCache: a change of HTTP connection must not restart the decoder or cache writer. */
internal class MusicHttpSource(
    private val regular: HttpDataSource.Factory,
    private val probe: HttpDataSource.Factory,
    private val safeDuration: (String?) -> Long,
    private val isMusic: () -> Boolean,
) : DataSource {
    private val listeners = mutableListOf<TransferListener>()
    private var source = regular.createDataSource()
    private var initial: DataSpec? = null
    private var size = -1L
    private var started = 0L
    private var received = 0L

    override fun addTransferListener(transferListener: TransferListener) {
        listeners.add(transferListener)
        source.addTransferListener(transferListener)
    }

    override fun open(dataSpec: DataSpec): Long {
        initial = null
        received = 0L
        if (dataSpec.httpMethod != DataSpec.HTTP_METHOD_GET ||
            dataSpec.key?.startsWith("spotui-yt-v3:") != true ||
            dataSpec.uri.host?.endsWith(".googlevideo.com") != true || !isMusic()) return source.open(dataSpec)

        return try {
            openMusic(dataSpec)
        } catch (failure: IOException) {
            // A stale pooled socket can fail before the first byte. Reopen this
            // exact request once without discarding the recording or cached spans.
            if (failure is HttpDataSource.InvalidResponseCodeException ||
                !StreamReadRecovery(-1).retry(failure, networkAudio = true)) throw failure
            close()
            openMusic(dataSpec)
        }
    }

    private fun openMusic(dataSpec: DataSpec): Long {
        val header = MusicRangePolicy.initialHeader(dataSpec.position, dataSpec.length,
            dataSpec.uri.getQueryParameter("clen")?.toLongOrNull(),
            dataSpec.httpRequestHeaders.keys.any { it.equals("Range", true) })
            ?: return source.open(dataSpec)
        size = try {
            source.open(dataSpec.withAdditionalHeaders(mapOf("Range" to header)))
        } catch (failure: HttpDataSource.InvalidResponseCodeException) {
            if (failure.responseCode !in listOf(400, 403, 416)) throw failure
            source.close()
            return source.open(dataSpec)
        }
        if (size > 0) initial = dataSpec
        started = SystemClock.elapsedRealtime()
        return size
    }

    override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
        val spec = initial
        if (spec != null && length > 0 &&
            MusicRangePolicy.slowRead(received, size, safeDuration(spec.key), SystemClock.elapsedRealtime() - started)) {
            initial = null
            val candidate = probe.createDataSource()
            listeners.forEach(candidate::addTransferListener)
            try {
                // Explicit header with position zero avoids DefaultHttpDataSource silently
                // reading and discarding the prefix if the host ignores the range.
                val remaining = candidate.open(spec.withAdditionalHeaders(mapOf("Range" to "bytes=" + received + "-")))
                val range = candidate.responseHeaders.entries.firstOrNull {
                    it.key.equals("Content-Range", true)
                }?.value?.firstOrNull()
                if (candidate.responseCode == 206 && remaining == size - received &&
                    MusicRangePolicy.exactSuffix(range, received, size)) {
                    // Keep the original open until the replacement has actually delivered audio.
                    val count = candidate.read(buffer, offset, length)
                    if (count > 0) {
                        val original = source
                        source = candidate
                        runCatching { original.close() }
                        return count
                    }
                }
            } catch (_: IOException) {
                // The original connection is still positioned at the first unread byte.
            } finally {
                if (source !== candidate) runCatching { candidate.close() }
            }
        }
        return source.read(buffer, offset, length).also { if (it > 0) received += it }
    }

    internal fun responseCode(): Int = source.responseCode
    override fun getUri(): Uri? = source.uri
    override fun getResponseHeaders(): Map<String, List<String>> = source.responseHeaders
    override fun close() {
        initial = null
        try { source.close() } finally {
            source = regular.createDataSource()
            listeners.forEach(source::addTransferListener)
        }
    }
}
