package com.music.spotui.sync

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class ListeningMergeTest {
    @Test fun offlineReplicasConvergeAndDelayedMessagesCannotDoubleCount() {
        fun replica(device: String, ms: Long, stamp: Long): SyncTree {
            val monthly = JSONObject().put("elapsed", JSONObject().put("01m" + device, ms))
            return SyncTree.changed(emptyMap(), SyncTree.flatten(monthly), SyncStamp(stamp, 0, device), true)
        }
        val phone = replica("phone", 90_000L, 10)
        val old = replica("phone", 30_000L, 25)
        val tablet = replica("tablet", 40_000L, 12)
        val a = phone.merge(tablet).merge(old).merge(tablet)
        val b = old.merge(tablet).merge(phone)
        fun total(tree: SyncTree, device: String, own: Long) =
            own + DailyListening.offsetsForMonth("2027-01", tree.value() as JSONObject, device).getValue("2027-01-01m")
        assertEquals(130_000L, total(a, "phone", 90_000L))
        assertEquals(130_000L, total(b, "tablet", 40_000L))
    }
}
