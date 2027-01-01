package com.music.spotui.di

import com.music.spotui.util.ExpiringLruCache

/** Preview URLs may be rejected before the first frame. They are never a library selection. */
internal class StorySelections {
    private val byUrl = ExpiringLruCache<String, String>(24, 10 * 60_000L)

    fun workKey(song: String, fresh: Boolean, preview: Boolean): String {
        val key = if (fresh) "fresh:" + song else song
        return if (preview) "preview:" + key else key
    }

    fun resolved(preview: Boolean, url: String, videoId: String, commit: () -> Unit) {
        if (preview) byUrl.put(url, videoId) else commit()
    }

    fun videoForRejectedUrl(url: String): String? = byUrl.get(url)
}
