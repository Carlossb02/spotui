package com.music.spotui.ui.notification

/** Keep only the newest replacement while a cover is loading. Never hold a callback for an idle key. */
internal class ArtworkRequests {
    private val loading = mutableMapOf<String, String>()
    private val pending = mutableMapOf<String, Pair<String, () -> Unit>>()

    @Synchronized fun begin(id: String, uri: String, refresh: Boolean, onReady: () -> Unit): Boolean {
        val active = loading[id]
        if (active == null) {
            loading[id] = uri
            return true
        }
        if (uri.isNotBlank() && (refresh || active != uri)) pending[id] = uri to onReady
        return false
    }

    @Synchronized fun finish(id: String): Pair<String, () -> Unit>? {
        loading.remove(id)
        return pending.remove(id)
    }
}
