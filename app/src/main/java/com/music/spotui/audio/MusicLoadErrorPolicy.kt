package com.music.spotui.audio

import androidx.media3.common.C
import androidx.media3.datasource.HttpDataSource
import androidx.media3.exoplayer.upstream.DefaultLoadErrorHandlingPolicy
import androidx.media3.exoplayer.upstream.LoadErrorHandlingPolicy.LoadErrorInfo

/** Return a refused signed URL to the owner immediately so it can resolve a fresh one. */
@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
internal class MusicLoadErrorPolicy(private val music: () -> Boolean) : DefaultLoadErrorHandlingPolicy() {
    override fun getRetryDelayMsFor(loadErrorInfo: LoadErrorInfo): Long {
        val spec = loadErrorInfo.loadEventInfo.dataSpec
        val code = generateSequence<Throwable>(loadErrorInfo.exception) { it.cause }
            .filterIsInstance<HttpDataSource.InvalidResponseCodeException>().firstOrNull()?.responseCode
        if (PlaybackLoadingPolicy.renewImmediately(music(), spec.uri.host, code)) return C.TIME_UNSET
        return super.getRetryDelayMsFor(loadErrorInfo)
    }
}
