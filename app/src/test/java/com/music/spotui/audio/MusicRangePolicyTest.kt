package com.music.spotui.audio

import org.junit.Assert.*
import org.junit.Test

class MusicRangePolicyTest {
    @Test fun renewalNeedsRealAudioBytesAndSuccessStatus() {
        for (code in listOf(400, 401, 403, 405, 410, 429, 503, -1))
            assertFalse(MusicRangePolicy.confirmedOpen(code, 1024))
        for (code in listOf(200, 206)) {
            assertFalse(MusicRangePolicy.confirmedOpen(code, -1))
            assertFalse(MusicRangePolicy.confirmedOpen(code, 0))
            assertTrue(MusicRangePolicy.confirmedOpen(code, 512))
        }
    }

    @Test fun explicitRangeOnlyForUnboundedStart() {
        assertEquals("bytes=0-4095", MusicRangePolicy.initialHeader(0, -1, 4096, false))
        assertEquals("bytes=0-", MusicRangePolicy.initialHeader(0, -1, null, false))
        assertNull(MusicRangePolicy.initialHeader(400, -1, 4096, false))
        assertNull(MusicRangePolicy.initialHeader(0, 512, 4096, false))
        assertNull(MusicRangePolicy.initialHeader(0, -1, 4096, true))
    }

    @Test fun twoTimesRealtimeOnlyTriggersOnceThereIsEnoughReserve() {
        assertFalse(MusicRangePolicy.slowRead(8000, 200000, 200000, 4000))
        assertTrue(MusicRangePolicy.slowRead(22000, 200000, 200000, 11000))
        assertFalse(MusicRangePolicy.slowRead(70000, 200000, 200000, 11000))
        assertFalse(MusicRangePolicy.slowRead(190000, 200000, 200000, 95000))
        assertFalse(MusicRangePolicy.slowRead(22000, -1, 200000, 11000))
    }

    @Test fun rejectPartialOrMisalignedReplacement() {
        assertTrue(MusicRangePolicy.exactSuffix("bytes 50-99/100", 50, 100))
        assertFalse(MusicRangePolicy.exactSuffix("bytes 49-99/100", 50, 100))
        assertFalse(MusicRangePolicy.exactSuffix("bytes 50-98/100", 50, 100))
        assertFalse(MusicRangePolicy.exactSuffix(null, 50, 100))
    }
}
