package com.music.spotui.di

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class PlaybackResolutionWorkTest {
    @Test fun anExhaustedForegroundResolutionIsNotRepeatedByAnotherWaiter() = runBlocking {
        withTimeout(3_000) {
            val work = PlaybackResolutionWork<String, String>(this)
            val started = CompletableDeferred<Unit>()
            val finish = CompletableDeferred<Unit>()
            val initial = async {
                work.resolve("track", foreground = true) {
                    started.complete(Unit)
                    finish.await()
                    null
                }
            }
            started.await()
            val joined = async(start = CoroutineStart.UNDISPATCHED) {
                work.resolve("track", foreground = true) { error("Repeated an exhausted foreground retry cycle") }
            }
            finish.complete(Unit)
            assertNull(initial.await())
            assertNull(joined.await())
        }
    }

    @Test fun aFailedPreloadStillLeavesTheForegroundRetriesAvailable() = runBlocking {
        withTimeout(3_000) {
            val work = PlaybackResolutionWork<String, String>(this)
            val preloadStarted = CompletableDeferred<Unit>()
            val finishPreload = CompletableDeferred<Unit>()
            val preload = async {
                work.resolve("track", foreground = false) {
                    preloadStarted.complete(Unit)
                    finishPreload.await()
                    null
                }
            }
            preloadStarted.await()
            val foreground = async(start = CoroutineStart.UNDISPATCHED) {
                work.resolve("track", foreground = true) { "same recording with a fresh URL" }
            }
            finishPreload.complete(Unit)
            assertNull(preload.await())
            assertEquals("same recording with a fresh URL", foreground.await())
        }
    }

    @Test fun aSuccessfulPreloadDoesNotRestartTheNetworkWork() = runBlocking {
        withTimeout(3_000) {
            val work = PlaybackResolutionWork<String, String>(this)
            val preloadStarted = CompletableDeferred<Unit>()
            val finishPreload = CompletableDeferred<Unit>()
            val preload = async {
                work.resolve("track", foreground = false) {
                    preloadStarted.complete(Unit)
                    finishPreload.await()
                    "prepared audio"
                }
            }
            preloadStarted.await()
            val foreground = async(start = CoroutineStart.UNDISPATCHED) {
                work.resolve("track", foreground = true) { error("Discarded a successful preload") }
            }
            finishPreload.complete(Unit)
            assertEquals("prepared audio", preload.await())
            assertEquals("prepared audio", foreground.await())
        }
    }
}
