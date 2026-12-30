package com.music.spotui.sync

import android.content.Context
import com.music.spotui.data.preferences.historyClearGeneration
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import org.json.JSONObject

internal data class ListeningDay(val date: LocalDate, val music: Long, val podcasts: Long)

internal object DailyListening {
    val revision = MutableStateFlow(0L)
    private var lastWake = 0L
    private const val PREFIX = "history:time:"
    private fun prefs(context: Context) = context.getSharedPreferences("daily_listening_ms", 0)
    private fun remote(context: Context, uid: String) = context.getSharedPreferences("daily_remote_" + SyncTree.digest(uid), 0)

    fun split(end: Long, elapsed: Long, zone: ZoneId): Map<LocalDate, Long> {
        val days = linkedMapOf<LocalDate, Long>()
        var cursor = end - elapsed
        while (cursor < end) {
            val day = Instant.ofEpochMilli(cursor).atZone(zone).toLocalDate()
            val until = minOf(end, day.plusDays(1).atStartOfDay(zone).toInstant().toEpochMilli())
            days[day] = until - cursor
            cursor = until
        }
        return days
    }

    @Synchronized fun add(context: Context, end: Long, elapsed: Long, podcast: Boolean, epoch: Long, stopped: Boolean) {
        if (epoch != historyClearGeneration.get() || elapsed <= 0L) return
        val storage = prefs(context)
        val edit = storage.edit()
        if (!storage.contains("id")) edit.putString("id", java.util.UUID.randomUUID().toString())
        for ((day, ms) in split(end, elapsed, ZoneId.systemDefault())) {
            val key = day.toString() + if (podcast) "p" else "m"
            edit.putLong(key, storage.getLong(key, 0) + ms)
        }
        edit.apply()
        // Piggyback on normal history sync. Long sessions need an occasional wake of their own.
        val now = android.os.SystemClock.elapsedRealtime()
        if (now - lastWake >= 300_000L || stopped && (lastWake == 0L || now - lastWake >= 15_000L)) {
            lastWake = now
            GoogleDeviceSync.requestSync()
        }
        revision.update { it + 1 }
    }

    @Synchronized fun clear(context: Context) {
        prefs(context).edit().clear().apply()
        remote(context, GoogleDeviceSync.status.value.uid).edit().clear().apply()
        revision.update { it + 1 }
    }

    fun read(context: Context, year: Int? = null, month: Int? = null): List<ListeningDay> {
        val local = prefs(context).all
        val uid = GoogleDeviceSync.status.value.uid
        val other = if (uid.isNotBlank() && SyncOptions.enabled(SyncOptions.Category.HISTORY))
            remote(context, uid).all else emptyMap<String, Long>()
        fun total(key: String) = ((local[key] as? Long ?: 0L) + (other[key] as? Long ?: 0L)).coerceAtLeast(0L)
        return (local.keys + other.keys).filter { it.length == 11 }.map { it.take(10) }.distinct()
            .map { LocalDate.parse(it) }.filter { (year == null || it.year == year) && (month == null || it.monthValue == month) }
            .map { ListeningDay(it, total(it.toString() + "m"), total(it.toString() + "p")) }
            .filter { it.music + it.podcasts > 0L }.sortedByDescending { it.date }
    }

    // One document per month, with monotonic per-installation counters. No track identifiers.
    fun scan(context: Context, docs: Map<String, SyncTree>, put: (String, Any, Boolean) -> Unit) {
        val local = prefs(context).all
        val id = local["id"] as? String ?: return
        local.keys.filter { it.length == 11 }.groupBy { it.take(7) }.forEach { (month, days) ->
            val key = PREFIX + month
            val obj = docs[key]?.value() as? JSONObject ?: JSONObject()
            val elapsed = obj.optJSONObject("elapsed") ?: JSONObject().also { obj.put("elapsed", it) }
            var changed = false
            for (day in days) {
                val field = day.takeLast(3) + id
                val value = local[day] as Long
                if (value > elapsed.optLong(field)) {
                    elapsed.put(field, value)
                    changed = true
                }
            }
            if (changed) put(key, obj, true)
        }
    }

    // The local contribution is read directly from disk, including unsubmitted increments.
    fun offsetsForMonth(month: String, obj: JSONObject, id: String?): Map<String, Long> {
        val elapsed = obj.optJSONObject("elapsed") ?: return emptyMap()
        val resets = obj.optJSONObject("reset")
        val offsets = mutableMapOf<String, Long>()
        for (field in elapsed.keys()) {
            if (field.length < 4 || field[2] !in "mp") continue
            val date = month + "-" + field.take(2)
            if (runCatching { LocalDate.parse(date) }.isFailure) continue
            val day = date + field[2]
            val value = if (field.drop(3) == id) 0L else elapsed.optLong(field)
            offsets[day] = (offsets[day] ?: 0L) + value - (resets?.optLong(field) ?: 0L)
        }
        return offsets
    }

    fun project(context: Context, docs: Map<String, SyncTree>, uid: String) {
        if (uid.isBlank()) return
        val id = prefs(context).getString("id", null)
        val offsets = mutableMapOf<String, Long>()
        for ((key, tree) in docs) {
            if (!key.startsWith(PREFIX)) continue
            val obj = tree.value() as? JSONObject ?: continue
            offsets.putAll(offsetsForMonth(key.removePrefix(PREFIX), obj, id))
        }
        val cache = remote(context, uid)
        if (cache.all != offsets) {
            val edit = cache.edit().clear()
            offsets.forEach { (key, value) -> edit.putLong(key, value) }
            edit.apply()
            revision.update { it + 1 }
        }
    }
}
