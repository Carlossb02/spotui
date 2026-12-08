package com.music.spotui

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.music.spotui.data.preferences.clearCachedStream
import com.music.spotui.data.preferences.getVerifiedCachedStream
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
            setCachedStream(context, query, url, "YouTube", "OPUS", 360, "high", "same", 60_000)
            assertEquals(url, getVerifiedCachedStream(context, query, "high", "same")?.first)
            assertNull(getVerifiedCachedStream(context, query, "low", "same"))
            assertNull(getVerifiedCachedStream(context, query, "high", "edited"))
            clearCachedStream(context, query)
            assertNull(getVerifiedCachedStream(context, query, "high", "same"))

            setCachedStream(context, query, url, "YouTube", "OPUS", 360, "high", "same", 0)
            assertNull(getVerifiedCachedStream(context, query, "high", "same"))
        } finally {
            clearCachedStream(context, query)
        }
    }
}
