package com.music.spotui.audio

internal object QueuePreloadPolicy {
    const val MAX_TRACK_BYTES=32L*1024*1024
    // The player can stop loading at its time/byte limit even with data still missing.
    // Only progressive music should hold the queue until the whole track is ready.
    // Only the next lookup may overlap the current fill. Full downloads still wait.
    fun canResolveNext(queued: String?, next: String?, bufferedMs: Long, positionMs: Long, reserveMs: Long) =
        queued != null && queued == next && bufferedMs - positionMs >= reserveMs

    // The last fractions of a second can differ between catalog and decoder.
    // Allow one writer with a safe reserve. PositionWatch yields it below 12s.
    fun canWriteNext(queued: String?, next: String?, bufferedMs: Long, positionMs: Long, durationMs: Long) =
        queued != null && queued == next && (bufferedMs - positionMs >= 25_000L ||
            durationMs > 0 && bufferedMs >= durationMs - 500L)

    fun canStartQueue(
        remoteMusic: Boolean, durationMs: Long, positionMs: Long, bufferedMs: Long,
        reserveMs: Long, cached: Boolean, filling: Boolean
    ): Boolean {
        if (remoteMusic && cached) return true
        if (remoteMusic && filling) return false
        if (remoteMusic && durationMs > 0) return bufferedMs >= durationMs
        return bufferedMs - positionMs >= reserveMs || durationMs > 0 && bufferedMs >= durationMs - 500L
    }

    fun percent(loaded: Long, total: Long): Int? = when {
        total <= 0 -> null
        loaded >= total -> 100
        else -> (loaded.coerceAtLeast(0L).toDouble() / total * 100).toInt().coerceAtMost(99)
    }

    fun next(queue:List<String>,current:Int,count:Int):List<String> =
        if(current !in queue.indices)emptyList() else queue.asSequence().drop(current+1).filter(String::isNotBlank)
            .filterNot {it==queue[current]}.distinct().take(count.coerceIn(1,5)).toList()
    fun targetBytes(contentLength:Long?,durationMs:Int,bitrate:Int):Long =
        contentLength?.takeIf {it>0}?.coerceAtMost(MAX_TRACK_BYTES)
            ?: if(durationMs>0 && bitrate>0)(durationMs.toLong()*bitrate/8000+128*1024).coerceIn(512*1024,MAX_TRACK_BYTES)
            else 8L*1024*1024
}
