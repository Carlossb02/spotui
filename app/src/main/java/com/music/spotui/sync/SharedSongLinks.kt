package com.music.spotui.sync

import android.content.Context
import com.metrolist.innertube.utils.YouTubeUrlParser
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File
import java.util.UUID

/** Durable local projection of a Google account's private Drive catalogue. */
internal object SharedSongLinks {
    data class View(
        val owner: String = "",
        val links: Map<String, SongLinkEdit> = emptyMap(),
        val syncing: Boolean = false,
        val error: String? = null,
    )

    private class Account(val uid: String, val disk: SyncDisk, state: JSONObject) {
        var local = SongLinkReplica.parse(state.optJSONObject("local") ?: JSONObject())
        var combined = SongLinkReplica.parse(state.optJSONObject("combined") ?: JSONObject()).merge(local)
        var uploaded: String = state.optString("uploaded")
        fun save() = disk.write(JSONObject().put("local", local.json())
            .put("combined", combined.json()).put("uploaded", uploaded))
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val lock = Mutex()
    private val wake = Channel<Unit>(Channel.CONFLATED)
    private val edits = Channel<suspend () -> Unit>(Channel.UNLIMITED)
    private val mutable = MutableStateFlow(View())
    val view = mutable.asStateFlow()
    @Volatile private var active = false
    @Volatile private var syncJob: Job? = null
    private var account: Account? = null
    private lateinit var context: Context
    private val actor: String by lazy {
        val prefs = context.getSharedPreferences("drive_song_links", 0)
        prefs.getString("actor", null) ?: UUID.randomUUID().toString().also {
            check(prefs.edit().putString("actor", it).commit())
        }
    }
    private val spotifyIdPattern = Regex("[A-Za-z0-9]{22}")

    fun install(app: Context) {
        context = app.applicationContext
        scope.launch { for (edit in edits) edit() }
        scope.launch {
            GoogleDeviceSync.status.map { it.uid to it.authorized }.distinctUntilChanged().collect { (uid, authorized) ->
                lock.withLock {
                    if (uid != account?.uid) {
                        mutable.value = View(owner = uid)
                        account = null
                        if (uid.isNotBlank()) {
                            try {
                                account = openAccount(uid).also(::publish)
                            } catch (failure: Exception) {
                                if (failure is CancellationException) throw failure
                                mutable.value = View(owner = uid, error = "No se pudo abrir la base local de enlaces.")
                            }
                        }
                    }
                }
                if (authorized) requestSync()
            }
        }
        scope.launch {
            for (event in wake) {
                delay(1_500L)
                val job = launch { sync() }
                syncJob = job
                job.join()
                syncJob = null
            }
        }
        scope.launch {
            ConnectionState.online.collect { if (it) requestSync() }
        }
        scope.launch {
            while (true) {
                delay(60_000L)
                if (active) requestSync()
            }
        }
    }

    fun runtimeChanged(running: Boolean) {
        active = running
        if (running) requestSync() else syncJob?.cancel()
    }

    fun requestSync() { wake.trySend(Unit) }

    fun videoId(input: String): String? {
        val trimmed = input.trim()
        if (SongLinkEdit.videoIdPattern.matches(trimmed)) return trimmed
        val uri = runCatching { java.net.URI(if ("://" in trimmed) trimmed else "https://$trimmed") }.getOrNull()
            ?: return null
        if (uri.scheme !in setOf("https", "http") || uri.userInfo != null ||
            uri.host?.lowercase() !in setOf("www.youtube.com", "youtube.com", "music.youtube.com", "youtu.be")
        ) return null
        return YouTubeUrlParser.extractVideoId(uri.toString())?.takeIf(SongLinkEdit.videoIdPattern::matches)
    }

    fun key(query: String, spotifyId: String?): String? {
        if (query.isBlank() || query.startsWith("yt_ep:") || query.startsWith("sync_pending:") ||
            query.startsWith("file:") || query.startsWith("content:") || query.startsWith("/")) return null
        if (query.startsWith("yt_local:")) {
            return query.removePrefix("yt_local:").takeIf(SongLinkEdit.videoIdPattern::matches)?.let { "youtube:$it" }
        }
        YouTubeUrlParser.extractVideoId(query)?.let { return "youtube:$it" }
        val id = spotifyId?.removePrefix("spotify:track:")?.substringBefore('|')?.takeIf(spotifyIdPattern::matches)
        return id?.let { "spotify:$it" } ?: "query:" + SyncTree.digest(query.trim())
    }

    fun get(key: String?): SongLinkEdit? {
        val snapshot = mutable.value
        if (key == null || snapshot.owner.isBlank() || snapshot.owner != GoogleDeviceSync.status.value.uid) return null
        return snapshot.links[key]?.takeIf { it.videoId != null }
    }

    fun record(
        track: SongLinkTrack, videoId: String, manual: Boolean = false,
        owner: String = GoogleDeviceSync.status.value.uid,
        replaceFailed: SongLinkEdit? = null,
    ) {
        if (!SongLinkEdit.videoIdPattern.matches(videoId)) return
        enqueue(owner) { current, at ->
            val old = current.edits[track.key]
            if (old?.videoId == videoId && old.durationMs == 0L && track.durationMs > 0L && (!manual || old.manual)) {
                // Filling metadata must not outrank a concurrent manual edit or a deletion.
                return@enqueue SongLinkReplica(edits = mapOf(track.key to old.copy(durationMs = track.durationMs)))
            }
            if (old?.videoId != null && (!manual && old != replaceFailed || old.videoId == videoId && old.manual == manual)) return@enqueue null
            SongLinkReplica(edits = mapOf(track.key to SongLinkEdit(videoId, track.title,
                track.artist, manual, at, actor, track.durationMs.takeIf { it > 0 } ?: old?.durationMs ?: 0L)))
        }
    }

    fun fillDuration(owner: String, key: String, expected: SongLinkEdit, duration: Long) {
        if (duration <= 0L || expected.videoId == null || expected.durationMs > 0) return
        enqueue(owner) { current, _ ->
            if (current.edits[key] != expected) return@enqueue null
            SongLinkReplica(edits = mapOf(key to expected.copy(durationMs = duration)))
        }
    }

    fun invalidate(key: String?, expected: SongLinkEdit? = null) {
        if (key == null) return
        enqueue { current, at ->
            val old = current.edits[key]
            if (expected != null && old != expected) return@enqueue null
            SongLinkReplica(edits = mapOf(key to SongLinkEdit(null, "", "", false, at, actor)))
        }
    }

    suspend fun edit(owner: String, key: String, videoId: String) = mutate(owner) { current, at ->
        require(SongLinkEdit.videoIdPattern.matches(videoId))
        val row = current.edits[key]?.takeIf { it.videoId != null } ?: return@mutate null
        SongLinkReplica(edits = mapOf(key to row.copy(videoId = videoId, manual = true, at = at, actor = actor)))
    }

    suspend fun remove(owner: String, keys: Set<String>) = mutate(owner) { _, at ->
        SongLinkReplica(edits = keys.associateWith { SongLinkEdit(null, "", "", false, at, actor) })
    }

    suspend fun clear(owner: String) = mutate(owner) { _, at -> SongLinkReplica(clearedAt = at) }

    private fun enqueue(uid: String = GoogleDeviceSync.status.value.uid, change: (SongLinkReplica, Long) -> SongLinkReplica?) {
        if (uid.isBlank()) return
        edits.trySend {
            try {
                mutate(uid, change)
            } catch (failure: Exception) {
                if (failure is CancellationException) throw failure
                mutable.update { if (it.owner == uid) it.copy(error = "No se pudo guardar el enlace.") else it }
            }
        }
    }

    private fun openAccount(uid: String): Account {
        val directory = File(context.filesDir, "shared_song_links").apply { mkdirs() }
        val disk = SyncDisk(File(directory, SyncTree.digest(uid) + ".json"))
        return Account(uid, disk, disk.read())
    }

    private fun publish(session: Account) {
        if (session.uid == GoogleDeviceSync.status.value.uid)
            mutable.update { it.copy(owner = session.uid, links = session.combined.edits) }
    }

    private suspend fun mutate(owner: String, change: (SongLinkReplica, Long) -> SongLinkReplica?) = withContext(Dispatchers.IO) {
        lock.withLock {
            check(owner.isNotBlank() && GoogleDeviceSync.status.value.uid == owner) { "La cuenta de Google ha cambiado." }
            val session = account?.takeIf { it.uid == owner } ?: openAccount(owner).also { account = it }
            val at = maxOf(System.currentTimeMillis(), session.combined.lastEditAt + 1)
            val delta = change(session.combined, at) ?: return@withLock
            val local = session.local.merge(delta)
            val combined = session.combined.merge(delta)
            session.disk.write(JSONObject().put("local", local.json())
                .put("combined", combined.json()).put("uploaded", session.uploaded))
            session.local = local
            session.combined = combined
            publish(session)
            requestSync()
        }
    }

    private suspend fun sync() {
        val status = GoogleDeviceSync.status.value
        if (!active || !status.authorized || status.needsDrive || status.driveBlocked || !ConnectionState.online.value) return
        val session = lock.withLock { account?.takeIf { it.uid == status.uid } } ?: return
        mutable.update { if (it.owner == session.uid) it.copy(syncing = true, error = null) else it }
        try {
            val token = GoogleDeviceSync.driveToken()
            if (GoogleDeviceSync.status.value.uid != session.uid) return
            val drive = DriveSyncStore.shared(context, session.uid)
            var remote = SongLinkReplica()
            for (pointer in drive.songLinkReplicas(token).values) {
                currentCoroutineContext().ensureActive()
                remote = remote.merge(SongLinkReplica.parse(drive.get(pointer, token)))
            }
            val upload = lock.withLock {
                if (account !== session || GoogleDeviceSync.status.value.uid != session.uid) return
                session.combined = session.combined.merge(remote)
                session.local = session.local.merge(SongLinkReplica(clearedAt = session.combined.clearedAt))
                session.save()
                publish(session)
                session.local.json()
            }
            val hash = SyncTree.digest(upload.toString())
            if ((upload.optLong("clear") > 0 || upload.getJSONObject("links").length() > 0) &&
                active && session.uploaded != hash && GoogleDeviceSync.status.value.uid == session.uid
            ) {
                drive.put("song-links:$actor", upload, token)
                lock.withLock {
                    if (account === session) {
                        session.uploaded = hash
                        session.save()
                    }
                }
            }
        } catch (failure: Exception) {
            if (failure is CancellationException) throw failure
            mutable.update {
                if (it.owner == session.uid) it.copy(error = "No se pudieron sincronizar los enlaces. Los cambios siguen guardados en este dispositivo.") else it
            }
        } finally {
            mutable.update { if (it.owner == session.uid) it.copy(syncing = false) else it }
        }
    }
}
