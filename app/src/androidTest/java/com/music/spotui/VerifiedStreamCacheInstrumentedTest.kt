package com.music.spotui

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.music.spotui.data.preferences.clearCachedStream
import com.music.spotui.data.preferences.getVerifiedCachedStream
import com.music.spotui.data.preferences.getCachedStream
import com.music.spotui.data.preferences.setCachedStream
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class VerifiedStreamCacheInstrumentedTest {
    @Test
    fun rejectsStaleProofChangesAndInvalidatedUrls() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val query = "test:verified-cache"
        val url = "https://example.com/audio"
        try {
            setCachedStream(context, query, url, "YouTube", "OPUS", 360, "high", "same", 60_000, networkHandle = 4L)
            assertEquals(url, getVerifiedCachedStream(context, query, "high", "same", 4L)?.first)
            assertNull(getVerifiedCachedStream(context, query, "low", "same", 4L))
            assertNull(getVerifiedCachedStream(context, query, "high", "edited", 4L))
            assertNull(getVerifiedCachedStream(context, query, "high", "same", 5L))
            assertNull(getCachedStream(context, query, "high", 5L))
            assertEquals(url, getCachedStream(context, query, "high")?.first)
            clearCachedStream(context, query)
            assertNull(getVerifiedCachedStream(context, query, "high", "same", 4L))

            setCachedStream(context, query, url, "YouTube", "OPUS", 360, "high", "same", 0)
            assertNull(getVerifiedCachedStream(context, query, "high", "same", 4L))
        } finally {
            clearCachedStream(context, query)
        }
    }
}
