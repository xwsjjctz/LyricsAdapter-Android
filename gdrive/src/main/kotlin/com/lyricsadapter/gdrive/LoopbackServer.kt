package com.lyricsadapter.gdrive

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import java.io.BufferedInputStream
import java.io.Closeable
import java.io.IOException
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketTimeoutException
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes

/** What the browser's callback said, once its `state` had been checked. */
sealed interface LoopbackCallback {
    /** The user agreed: [code] is the authorisation code, useless without the PKCE verifier this app keeps. */
    data class Authorized(val code: String) : LoopbackCallback

    /** The user refused, or Google refused the request; [error] is Google's code for it. */
    data class Denied(val error: String) : LoopbackCallback

    /** Nothing arrived before the attempt's time ran out. */
    data object TimedOut : LoopbackCallback
}

/**
 * The loopback redirect of RFC 8252 §7.3, the one a Google Desktop OAuth client
 * is registered for: Google accepts `http://127.0.0.1:<port>` and matches it by
 * path, ignoring the port, so an ephemeral port works and two attempts can never
 * collide. The socket listens on the loopback interface only, so nothing on the
 * network can reach it.
 *
 * The callback carries the code. The server answers with a plain 200 page: it
 * shows that the app received the authorisation and tries to open [RETURN_URL]
 * on its own, with a button that does the same for a browser that blocks a
 * navigation to a custom scheme (many ROM browsers do). A 200 rather than a 302
 * is what keeps that page on screen when the jump is blocked. Nothing is ever
 * put in the custom URI itself: the code stays in the app and never enters the
 * browser's address bar.
 *
 * A request whose `state` does not match the pending attempt — a stale tab, a
 * forged request, another app's guess — is answered 400 and ignored, leaving the
 * authorisation the user is still completing in the browser alone.
 */
class LoopbackServer private constructor(private val socket: ServerSocket, val redirectUri: String) : Closeable {
    /**
     * Waits for the callback that carries [expectedState] and returns what it
     * said. Requests that belong to no pending attempt are answered and skipped.
     * Call [close] (or cancel the caller) to end the wait early.
     */
    suspend fun awaitCallback(expectedState: String, timeout: Duration = DEFAULT_TIMEOUT): LoopbackCallback =
        withContext(Dispatchers.IO) {
            val deadline = System.nanoTime() + timeout.inWholeNanoseconds
            while (true) {
                val remainingMillis = (deadline - System.nanoTime()) / 1_000_000
                if (remainingMillis <= 0) return@withContext LoopbackCallback.TimedOut
                // Woken at least once a second, so a socket closed by [close] is noticed and the deadline is checked.
                socket.soTimeout = remainingMillis.coerceAtMost(MAX_WAIT_MILLIS).toInt()
                val connection = try {
                    runInterruptible { socket.accept() }
                } catch (_: SocketTimeoutException) {
                    continue
                } catch (error: IOException) {
                    // Closing the socket is how a cancelled or abandoned attempt ends the wait.
                    currentCoroutineContext().ensureActive()
                    throw DriveException(error.message ?: error.javaClass.simpleName, error)
                }
                connection.use { answered ->
                    val callback = try {
                        answer(answered, expectedState)
                    } catch (_: IOException) {
                        // A client that sent nothing readable (a port scan, a truncated request) is not the callback.
                        null
                    }
                    if (callback != null) return@withContext callback
                }
            }
            @Suppress("UNREACHABLE_CODE")
            LoopbackCallback.TimedOut
        }

    override fun close() {
        runCatching { socket.close() }
    }

    /** Reads one request and answers it; null means it was ignored (a favicon, a damaged or mistyped request) and the wait goes on. */
    private fun answer(connection: Socket, expectedState: String): LoopbackCallback? {
        connection.soTimeout = READ_TIMEOUT_MILLIS
        val input = BufferedInputStream(connection.getInputStream())
        val requestLine = readLine(input) ?: return null
        // The callback is a GET with no body; the headers are read to the blank line and dropped.
        while (true) {
            val header = readLine(input) ?: break
            if (header.isEmpty()) break
        }
        val parts = requestLine.split(' ')
        if (parts.size < 2 || !parts[0].equals("GET", ignoreCase = true)) {
            respond(connection, 405, page("Method not allowed", "只有浏览器带回来的回调可以应答。", "Only the callback can be answered here."))
            return null
        }
        val url = "http://127.0.0.1${parts[1]}".toHttpUrlOrNull()
        if (url == null || url.encodedPath != PATH) {
            respond(connection, 404, page("Not found", "这里只接收 Google 授权后的回调。", "Only Google's callback is received here."))
            return null
        }
        if (url.queryParameter("state") != expectedState) {
            // Not this attempt's callback: answered and dropped, without ending the attempt.
            respond(connection, 400, page("State mismatch", "这个回调不属于当前这次授权，已忽略。", "This callback belongs to no pending authorisation."))
            return null
        }
        val error = url.queryParameter("error")
        if (error != null) {
            respond(
                connection,
                200,
                page("Authorization refused", "授权没有完成：$error。", "The authorisation did not complete: $error.", jump = true),
            )
            return LoopbackCallback.Denied(error)
        }
        val code = url.queryParameter("code")
        if (code.isNullOrEmpty()) {
            respond(connection, 400, page("Missing code", "回调里没有授权码。", "The callback carried no authorisation code."))
            return null
        }
        respond(
            connection,
            200,
            page("Authorization received", "已收到授权，正在回到 LyricsAdapter。", "Authorisation received. Returning to LyricsAdapter.", jump = true),
        )
        return LoopbackCallback.Authorized(code)
    }

    /** A request line or header, bounded so a hostile request cannot make the app read for ever. */
    private fun readLine(input: BufferedInputStream): String? {
        val line = StringBuilder()
        while (true) {
            val byte = input.read()
            if (byte == -1) return if (line.isEmpty()) null else line.toString()
            if (byte == '\n'.code) return line.toString().trimEnd('\r')
            if (line.length >= MAX_LINE) return null
            line.append(byte.toChar())
        }
    }

    private fun respond(connection: Socket, status: Int, body: String) {
        val bytes = body.toByteArray(Charsets.UTF_8)
        val head = buildString {
            append("HTTP/1.1 ").append(status).append(' ').append(reason(status)).append("\r\n")
            append("Content-Type: text/html; charset=utf-8\r\n")
            append("Content-Length: ").append(bytes.size).append("\r\n")
            append("Cache-Control: no-store\r\n")
            append("Referrer-Policy: no-referrer\r\n")
            append("Connection: close\r\n\r\n")
        }
        connection.getOutputStream().apply {
            write(head.toByteArray(Charsets.US_ASCII))
            write(bytes)
            flush()
        }
    }

    private fun reason(status: Int): String = when (status) {
        200 -> "OK"
        400 -> "Bad Request"
        404 -> "Not Found"
        405 -> "Method Not Allowed"
        else -> "OK"
    }

    /**
     * A plain page in the browser tab the callback ended in: what happened, and
     * a button that returns to the app. When [jump] is set the page also tries to
     * open [RETURN_URL] by itself after a second, which many browsers block for a
     * custom scheme; the button is what they need then, and a 200 rather than a
     * 302 is what keeps this page visible when the jump is blocked. It never
     * contains the code, a token or anything else worth reading.
     */
    private fun page(title: String, chinese: String, english: String, jump: Boolean = false): String = buildString {
        append("<!doctype html><html lang=\"zh\"><head><meta charset=\"utf-8\">")
        append("<meta name=\"viewport\" content=\"width=device-width, initial-scale=1\">")
        if (jump) append("<meta http-equiv=\"refresh\" content=\"1;url=").append(RETURN_URL).append("\">")
        append("<title>").append(escapeHtml(title)).append(" — LyricsAdapter</title>")
        append("<style>body{font:16px/1.6 system-ui,sans-serif;margin:0;display:flex;min-height:100vh;align-items:center;")
        append("justify-content:center;background:#111;color:#eee}main{max-width:22em;padding:2em;text-align:center}")
        append("h1{font-size:1.3em;margin:0 0 .6em}p{margin:.4em 0;color:#bbb}")
        append("a{display:inline-block;margin-top:1.4em;padding:.7em 1.4em;border-radius:999px;background:#3b82f6;color:#fff;")
        append("text-decoration:none;font-weight:600}</style></head><body><main><h1>").append(escapeHtml(title)).append("</h1>")
        append("<p>").append(escapeHtml(chinese)).append("</p>")
        append("<p>").append(escapeHtml(english)).append("</p>")
        append("<a href=\"").append(RETURN_URL).append("\">返回 LyricsAdapter · Back to the app</a>")
        append("</main></body></html>")
    }

    private fun escapeHtml(text: String): String = text
        .replace("&", "&amp;")
        .replace("<", "&lt;")
        .replace(">", "&gt;")
        .replace("\"", "&quot;")

    companion object {
        /** The path part of the redirect URI; Google matches a Desktop client's loopback redirect by path. */
        const val PATH = "/gdrive-auth"

        /** What the callback page tries to open, and what its button opens, to bring the app forward. */
        const val RETURN_URL = "lyricsadapter://gdrive-auth-done"

        /** How long an authorisation attempt may wait for the browser, after which the socket is released. */
        val DEFAULT_TIMEOUT: Duration = 5.minutes

        /** Stops one slow client (never the authorisation itself) from holding the socket for ever. */
        private const val READ_TIMEOUT_MILLIS = 5_000

        /** The longest the accept wait is set to at once, so closing the socket is noticed promptly. */
        private const val MAX_WAIT_MILLIS = 1_000L

        /** A request line or header longer than this is dropped rather than read. */
        private const val MAX_LINE = 4 * 1024

        /** Starts listening on 127.0.0.1, on a free port, and returns the server with the redirect URI Google needs. */
        fun open(): LoopbackServer {
            val loopback = InetAddress.getByAddress(byteArrayOf(127, 0, 0, 1))
            val socket = ServerSocket(0, 50, loopback)
            return LoopbackServer(socket, "http://127.0.0.1:${socket.localPort}$PATH")
        }
    }
}
