package com.music.spotui.di

import android.content.Context
import android.os.SystemClock
import android.util.Log
import com.music.spotui.data.entity.SongsModel
import com.music.spotui.data.preferences.historyClearGeneration
import com.music.spotui.data.preferences.storeQualifiedListening
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel

/** One service-owned recorder, independent of screen lifecycle and decorative video players. */
internal object ListeningRecorder {
    // Only the primary player owns wall time. Incoming crossfades qualify plays separately.
    private val clock = AudibleClock()
    private var pending = 0L
    private var pendingEpoch = 0L
    private var lastContext: Context? = null
    private val timerWrites = Channel<() -> Unit>(Channel.UNLIMITED)
    private fun flush(stopped: Boolean = false) {
        val ctx = lastContext ?: return
        val ms = pending
        val generation = pendingEpoch
        val podcast = session?.podcast ?: return
        if (ms <= 0L) return
        val end = System.currentTimeMillis()
        pending = 0L
        timerWrites.trySend { com.music.spotui.sync.DailyListening.add(ctx, end, ms, podcast, generation, stopped) }
    }
    private val lock = Any()
    private var session: QualifiedListeningSession? = null
    private var epoch = 0L
    private var incoming: QualifiedListeningSession? = null
    private var incomingUrl: String? = null
    private var incomingEpoch = 0L
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private data class Write(val context: Context, val entry: com.music.spotui.data.preferences.HistoryEntry, val epoch: Long)
    private val writes = Channel<Write>(Channel.UNLIMITED)
    init { scope.launch { for (write in writes) runCatching { storeQualifiedListening(write.context, write.entry, write.epoch) }
        .onFailure { Log.w("ListeningHistory", "Could not store qualified listening session", it) } } }
    init { scope.launch {
        for (write in timerWrites) runCatching { write() }.onFailure { Log.w("ListeningHistory", "Daily counter", it) }
    } }
    fun stopSession() = synchronized(lock) {
        flush()
        clock.reset()
        session = null
    }
    fun begin(song: SongsModel) = synchronized(lock) {
        stopSession()
        epoch = historyClearGeneration.get()
        session = QualifiedListeningSession(song, System.currentTimeMillis(), java.util.UUID.randomUUID().toString().replace("-", "").take(16))
    }
    fun beginIncoming(song: SongsModel) = synchronized(lock) {
        incomingEpoch = historyClearGeneration.get()
        incomingUrl = song.url
        incoming = QualifiedListeningSession(song, System.currentTimeMillis(), java.util.UUID.randomUUID().toString().replace("-", "").take(16))
    }
    fun sampleIncoming(context: Context, playing: Boolean, durationMs: Long) = synchronized(lock) {
        incoming?.sample(SystemClock.elapsedRealtime(), playing, durationMs)?.let {
            writes.trySend(Write(context.applicationContext, it, incomingEpoch))
        }
    }
    fun promoteIncoming(song: SongsModel) = synchronized(lock) {
        flush()
        if (incomingUrl == song.url && incoming != null) { session = incoming; epoch = incomingEpoch }
        else begin(song)
        discardIncoming()
    }
    fun discardIncoming() = synchronized(lock) { incoming = null; incomingUrl = null }
    fun sample(context: Context, playing: Boolean, durationMs: Long) = synchronized(lock) {
        val now = SystemClock.elapsedRealtime()
        val generation = historyClearGeneration.get()
        if (pendingEpoch != generation) {
            pending = 0L
            pendingEpoch = generation
            clock.reset()
        }
        lastContext = context.applicationContext
        pending += clock.sample(now, playing && session != null)
        if (!playing || pending >= 10_000L) flush(stopped = !playing)
        session?.sample(now, playing, durationMs)?.let {
            writes.trySend(Write(context.applicationContext, it, epoch))
        }
    }
}

internal class AudibleClock {
    private var start: Long? = null
    fun reset() { start = null }
    fun sample(now: Long, playing: Boolean): Long {
        val interval = start?.let { (now - it).coerceAtLeast(0L) } ?: 0L
        start = if (playing) now else null
        return interval
    }
}
