package com.music.spotui.sync

import org.junit.Assert.assertEquals
import org.junit.Test

class SyncDeviceIdentityTest {
    @Test fun reinstallsDoNotHideTwoDistinctKnownTabletsOfTheSameModel() {
        val stale = GoogleDeviceSync.Device("Tablet X", false, 1, "old-install")
        val current = GoogleDeviceSync.Device("Tablet X", true, 2, "android-one", "tablet")
        val otherTablet = GoogleDeviceSync.Device("Tablet X", false, 3, "android-two", "tablet")
        val activeLegacy = GoogleDeviceSync.Device("Tablet X", true, 3, "old-active", "tablet")
        val phone = GoogleDeviceSync.Device("Phone Y", false, 4, "legacy-phone", "phone")
        assertEquals(listOf(current, otherTablet, activeLegacy, phone),
            SyncDeviceIdentity.visibleDevices(listOf(stale, current, otherTablet, activeLegacy, phone)))
    }
}
