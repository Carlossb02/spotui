package com.music.spotui.data.preferences

import android.content.Context

internal enum class RecordingSelectorMode(val key: String, val label: String) {
    OPTIMIZED("recording", "Optimized recording selector"),
    CLASSIC("classic", "Classic selector"),
}

private const val PREFERENCES = "recording_selector"
private const val KEY_MODE = "mode"

internal fun recordingSelectorMode(context: Context): RecordingSelectorMode {
    val value = context.getSharedPreferences(PREFERENCES, Context.MODE_PRIVATE).getString(KEY_MODE, null)
    return RecordingSelectorMode.entries.firstOrNull { it.key == value } ?: RecordingSelectorMode.OPTIMIZED
}

internal fun setRecordingSelectorMode(context: Context, mode: RecordingSelectorMode) {
    context.getSharedPreferences(PREFERENCES, Context.MODE_PRIVATE).edit().putString(KEY_MODE, mode.key).apply()
}
