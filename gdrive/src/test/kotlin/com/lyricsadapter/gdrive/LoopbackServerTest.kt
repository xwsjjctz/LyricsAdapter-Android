package com.lyricsadapter.gdrive

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import java.io.BufferedInputStream
import java.net.InetSocketAddress
import java.net.Socket
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

class LoopbackServerTest {
    private class Response(val status: Int, val headers: Map<String, String>, val body: String) {
        val location: String? get() = headers["location"]
    }

    /** Sends one request on a fresh connection, the way the browser's redirect arrives, and reads what the server answers. */
    private fun request(server: LoopbackServer, target: String): Response {
        val url = java.net.URI(server.redirectUri)
        val bytes = Socket().use { socket ->
            socket.connect(InetSocketAddress(url.host, url.port), 5_000)
            socket.getOutputStream().apply {
                write("GET $target HTTP/1.1\r\nHost: ${url.host}\r\nConnection: close\r\n\r\n".toByteArray(Charsets.US_ASCII))
                flush()
            }
            BufferedInputStream(socket.getInputStream()).readBytes()
        }
        val text = String(bytes, Charsets.UTF_8)
        val head = text.substringBefore("\r\n\r\n")
        val lines = head.split("\r\n")
        val status = lines.first().split(' ')[1].toInt()
        val headers = lines.drop(1).mapNotNull { line ->
            val separator = line.indexOf(':')
            if (separator <= 0) null else line.substring(0, separator).lowercase() to line.substring(separator + 1).trim()
        }.toMap()
        return Response(status, headers, text.substringAfter("\r\n\r\n"))
    }

    @Test
    fun `listens on the loopback interface with Google's path`() {
        LoopbackServer.open().use { server ->
            assertTrue(server.redirectUri.startsWith("http://127.0.0.1:"), server.redirectUri)
            assertTrue(server.redirectUri.endsWith(LoopbackServer.PATH), server.redirectUri)
        }
    }

    @Test
    fun `answers the callback with a page that returns to the app and no code`() = runTest {
        LoopbackServer.open().use { server ->
            val callback = async(Dispatchers.IO) { server.awaitCallback("state-1") }

            val response = request(server, "${LoopbackServer.PATH}?code=4/authorised-code&state=state-1")

            // A 200 with the page, not a 302: a browser that blocks the jump to a custom scheme still shows the button.
            assertEquals(200, response.status)
            assertNull(response.location, "the answer must not redirect to the app by itself")
            assertTrue(response.body.contains("http-equiv=\"refresh\""), "the page must try the jump on its own")
            assertTrue(response.body.contains(LoopbackServer.RETURN_URL), "the page must link back to the app")
            assertFalse(response.body.contains("authorised-code"), "the page must not repeat the code")
            assertEquals(LoopbackCallback.Authorized("4/authorised-code"), callback.await())
        }
    }

    @Test
    fun `refuses a callback whose state is not the pending one and keeps waiting for the right one`() = runTest {
        LoopbackServer.open().use { server ->
            val callback = async(Dispatchers.IO) { server.awaitCallback("state-1") }

            val forged = request(server, "${LoopbackServer.PATH}?code=forged&state=state-2")
            val late = request(server, "${LoopbackServer.PATH}?code=real&state=state-1")

            assertEquals(400, forged.status)
            assertFalse(forged.body.contains("http-equiv=\"refresh\""), "a refused request must not pull the app forward")
            assertEquals(200, late.status)
            assertEquals(LoopbackCallback.Authorized("real"), callback.await())
        }
    }

    @Test
    fun `a refusal with the right state ends the attempt`() = runTest {
        LoopbackServer.open().use { server ->
            val callback = async(Dispatchers.IO) { server.awaitCallback("state-1") }

            val response = request(server, "${LoopbackServer.PATH}?error=access_denied&state=state-1")

            assertEquals(200, response.status)
            assertTrue(response.body.contains("access_denied"), "the page says why, and that is Google's code, not a secret")
            assertEquals(LoopbackCallback.Denied("access_denied"), callback.await())
        }
    }

    @Test
    fun `a wrong state on a refusal is refused too`() = runTest {
        LoopbackServer.open().use { server ->
            val callback = async(Dispatchers.IO) { server.awaitCallback("state-1") }

            assertEquals(400, request(server, "${LoopbackServer.PATH}?error=access_denied&state=state-2").status)
            assertEquals(200, request(server, "${LoopbackServer.PATH}?code=real&state=state-1").status)
            assertEquals(LoopbackCallback.Authorized("real"), callback.await())
        }
    }

    @Test
    fun `ignores requests that are not the callback`() = runTest {
        LoopbackServer.open().use { server ->
            val callback = async(Dispatchers.IO) { server.awaitCallback("state-1") }

            assertEquals(404, request(server, "/favicon.ico").status)
            assertEquals(200, request(server, "${LoopbackServer.PATH}?code=real&state=state-1").status)
            assertEquals(LoopbackCallback.Authorized("real"), callback.await())
        }
    }

    @Test
    fun `a connection that sends nothing leaves the attempt pending`() = runTest {
        LoopbackServer.open().use { server ->
            val callback = async(Dispatchers.IO) { server.awaitCallback("state-1") }
            val url = java.net.URI(server.redirectUri)
            Socket().use { socket -> socket.connect(InetSocketAddress(url.host, url.port), 5_000) }

            assertEquals(200, request(server, "${LoopbackServer.PATH}?code=real&state=state-1").status)
            assertEquals(LoopbackCallback.Authorized("real"), callback.await())
        }
    }

    @Test
    fun `gives up when the browser never comes back`() = runTest {
        LoopbackServer.open().use { server ->
            val callback = withContext(Dispatchers.IO) { server.awaitCallback("state-1", 200.milliseconds) }

            assertEquals(LoopbackCallback.TimedOut, callback)
        }
    }

    @Test
    fun `closing the server ends the wait`() = runTest {
        val server = LoopbackServer.open()
        val callback = async(Dispatchers.IO) { runCatching { server.awaitCallback("state-1", 30.seconds) } }
        Thread.sleep(100)
        server.close()

        val result = callback.await()
        assertTrue(result.exceptionOrNull() is DriveException, "closing must end the wait: ${result.getOrNull()}")
    }
}
