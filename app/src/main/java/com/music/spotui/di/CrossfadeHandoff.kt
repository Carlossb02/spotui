package com.music.spotui.di

/** One instance per overlap. Preparation and muted decoder startup do not move the queue. */
internal class CrossfadeHandoff {
    var promoted = false
        private set

    fun claim(playing: Boolean, gain: Float, wantsAudio: Boolean): Boolean {
        if (promoted || !playing || !gain.isFinite() || gain <= 0f || !wantsAudio) return false
        promoted = true
        return true
    }
}
