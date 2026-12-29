package com.music.spotui.providers

import com.metrolist.innertube.YouTube
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.yield
import org.junit.Assert.*
import org.junit.Test

class PodcastSearchTrafficTest {
    @Test fun audioFirstThenOneRequestPerKey() = runBlocking {
        var clock = 0L
        var calls = 0
        val limiter = PodcastSearchTraffic<String>({ clock < 600L }, { clock }, { clock += it })
        suspend fun lookup(filter: String = "show", session: Long = 1) =
            limiter.lookup("query", filter, session) {
                assertTrue(clock >= 600L)
                calls++
                yield()
                Result.success(filter)
            }
        val a = async { lookup() }
        val b = async { lookup() }
        assertEquals(a.await(), b.await())
        assertEquals(1, calls)
        assertEquals("episode", lookup("episode"))
        assertEquals(1000L, clock)
        lookup(session = 2)
        assertEquals(3, calls)
    }

    @Test fun refusalStopsOtherCatalogueCallsAndDoesNotCacheErrors() = runBlocking {
        var clock = 0L
        val limiter = PodcastSearchTraffic<String>({ false }, { clock }, { clock += it })
        assertNull(limiter.lookup("a", "", 0L) { Result.failure(YouTube.SearchRefused(429, "70")) })
        clock = 69999L
        assertNull(limiter.lookup("b", "", 0L) { error("too early") })
        clock++
        assertEquals("ok", limiter.lookup("a", "", 0L) { Result.success("ok") })
    }
}
