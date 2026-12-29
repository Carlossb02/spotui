package com.metrolist.innertube

import com.sun.net.httpserver.HttpServer
import io.ktor.client.HttpClient
import io.ktor.client.request.get
import io.ktor.client.statement.bodyAsText
import java.net.InetSocketAddress
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class TransportRotationTest {
    @Test fun newSocketAfterFailureAndNoRotationFromLateTimeout() = runBlocking {
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/") { exchange ->
            val bytes = exchange.remoteAddress.port.toString().toByteArray()
            exchange.sendResponseHeaders(200, bytes.size.toLong())
            exchange.responseBody.use { it.write(bytes) }
        }
        server.start()
        val tube = InnerTube()
        suspend fun port(name: String): String {
            val method = InnerTube::class.java.getDeclaredMethod(name).apply { isAccessible = true }
            val client = method.invoke(tube) as HttpClient
            return client.get("http://127.0.0.1:" + server.address.port + "/").bodyAsText()
        }
        try {
            val first = port("musicTransport")
            assertEquals(first, port("musicTransport"))
            val generation = tube.searchGeneration
            assertTrue(tube.renewMusicTransport(generation))
            val second = port("musicTransport")
            assertNotEquals(first, second)
            assertFalse(tube.renewMusicTransport(generation))
            assertEquals(second, port("musicTransport"))
            assertTrue(tube.renewMusicTransport(tube.searchGeneration))
            assertNotEquals(second, port("musicTransport"))
            val player = port("playerTransport")
            tube.renewPlayerTransport()
            assertNotEquals(player, port("playerTransport"))
        } finally {
            server.stop(0)
            tube.renewMusicTransport()
            tube.renewPlayerTransport(force = true)
        }
    }
}
