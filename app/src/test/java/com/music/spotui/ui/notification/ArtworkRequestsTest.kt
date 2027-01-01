package com.music.spotui.ui.notification

import org.junit.Assert.*
import org.junit.Test

class ArtworkRequestsTest {
    @Test fun duplicatesAndRefreshKeepOnlyLatestPendingCallback() {
        val requests = ArtworkRequests()
        assertTrue(requests.begin("id", "a", true) {})
        assertFalse(requests.begin("id", "a", false) {})
        assertNull(requests.finish("id"))
        assertTrue(requests.begin("id", "a", false) {})
        assertFalse(requests.begin("id", "a", true) {})
        assertFalse(requests.begin("id", "b", false) {})
        assertEquals("b", requests.finish("id")?.first)
        assertNull(requests.finish("id"))
    }

    @Test fun sameUrlEditDuringLoadIsNotLost() {
        val requests = ArtworkRequests()
        assertTrue(requests.begin("id", "a", false) {})
        assertFalse(requests.begin("id", "a", true) {})
        assertEquals("a", requests.finish("id")?.first)
        assertTrue(requests.begin("id", "a", false) {})
        assertNull(requests.finish("id"))
    }
}
