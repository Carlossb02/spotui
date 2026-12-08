package com.music.spotui.audio

import android.content.Context
import android.os.SystemClock
import android.util.Log
import com.music.spotui.BuildConfig

/** Monotonic timestamps let overlapping work be attributed without summing it twice. */
internal object AudioStartupTrace {
    private const val TAG = "SpotidroidTiming"
    private val enabled get() = Log.isLoggable(TAG, Log.DEBUG)

    @Volatile var referenceResolver = false
        private set

    fun configure(context: Context) {
        if (BuildConfig.DEBUG) {
            referenceResolver = context.getSharedPreferences("audio_startup_benchmark", Context.MODE_PRIVATE)
                .getBoolean("reference_resolver", false)
        }
    }

    inline fun event(stage: String, detail: () -> String = { "" }) {
        if (enabled) Log.d(TAG, "t=${SystemClock.elapsedRealtime()} stage=$stage ${detail()}")
    }
}
