package com.music.spotui.util

import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test

class KeyedMutexTest {
    @Test fun queuedCancellationDoesNotSplitTheLock() = runBlocking {
        val locks = KeyedMutex<String>()
        val entered = mutableListOf<Int>()
        val release = CompletableDeferred<Unit>()
        val first = launch(start = CoroutineStart.UNDISPATCHED) {
            locks.withLock("a") { entered.add(1); release.await() }
        }
        val waiting = launch(start = CoroutineStart.UNDISPATCHED) {
            locks.withLock("a") { entered.add(2) }
        }
        waiting.cancelAndJoin()
        val last = launch(start = CoroutineStart.UNDISPATCHED) {
            locks.withLock("a") { entered.add(3) }
        }
        locks.withLock("b") { assertEquals(2, locks.activeKeys) }
        assertEquals(listOf(1), entered)
        release.complete(Unit)
        joinAll(first, last)
        assertEquals(listOf(1, 3), entered)
        assertEquals(0, locks.activeKeys)
    }

    @Test fun uniqueRequestsAndFailuresLeaveNoLocks() = runBlocking {
        val locks = KeyedMutex<Int>()
        repeat(10000) { key -> locks.withLock(key) { Unit } }
        runCatching { locks.withLock(-1) { error("failed") } }
        assertEquals(0, locks.activeKeys)
    }
}
