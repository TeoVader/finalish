package dev.finalish.core.auth

import android.net.Uri
import androidx.core.net.toUri
import dev.finalish.BuildConfig
import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.URI
import kotlin.coroutines.coroutineContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout

/**
 * Minimal one-shot HTTP listener for loopback redirect URIs
 * (e.g. `http://127.0.0.1:8765/callback`). Lets people use their own Adobe
 * credential at runtime without rebuilding the app with a custom URI scheme.
 */
object LoopbackReceiver {

    private const val BACKLOG = 8

    /**
     * Opens and binds the loopback [ServerSocket] before the browser tab is launched, so a busy
     * port fails immediately and the listener is already accepting when Adobe redirects back.
     */
    fun open(redirectUri: String): ServerSocket {
        val port = runCatching { URI(redirectUri.trim()).port }.getOrDefault(-1)
            .takeIf { it in 1024..65535 }
            ?: throw IOException("Invalid loopback redirect port")
        val server = ServerSocket()
        return try {
            server.reuseAddress = true
            server.bind(InetSocketAddress(InetAddress.getByName("127.0.0.1"), port), BACKLOG)
            server
        } catch (e: IOException) {
            runCatching { server.close() }
            throw IOException("Loopback port $port is already in use", e)
        }
    }

    /**
     * Waits for the redirect of the sign-in whose authorize URL carried [expectedState]. A request
     * with a code or error but another state (another app on the phone hitting the port) is answered
     * 400 and ignored: only the real callback, or [timeoutMs], ends the wait.
     */
    suspend fun awaitRedirect(redirectUri: String, expectedState: String, timeoutMs: Long = 5 * 60_000L): Uri =
        withContext(Dispatchers.IO) {
            awaitRedirect(open(redirectUri), redirectUri, expectedState, timeoutMs)
        }

    /** Waits for the redirect on an already bound [server] and always closes it before returning. */
    suspend fun awaitRedirect(
        server: ServerSocket,
        redirectUri: String,
        expectedState: String,
        timeoutMs: Long = 5 * 60_000L,
        returnScheme: String = BuildConfig.APPLICATION_ID,
        pageStrings: SuccessPageStrings = SuccessPageStrings(),
    ): Uri = try {
        withContext(Dispatchers.IO) {
            val port = server.localPort
            val successPage = successHtml(returnScheme, pageStrings)
            server.soTimeout = 1_000
            withTimeout(timeoutMs) {
                while (true) {
                    coroutineContext.ensureActive()
                    val socket = try {
                        server.accept()
                    } catch (_: java.net.SocketTimeoutException) {
                        continue
                    }
                    socket.use { s ->
                        // Browsers open speculative connections that never send a request, and
                        // another app could trickle bytes or send huge lines: each connection gets
                        // a total deadline and bounded lines, so none can hold up the real redirect.
                        val requestLine = readRequest(s)
                        val path = requestLine.split(" ").getOrNull(1).orEmpty()
                        val callback = "http://127.0.0.1:$port$path"
                        val verdict = classify(requestLine, callback, redirectUri, expectedState)
                        val ok = verdict == Verdict.ACCEPT
                        val body = when (verdict) {
                            Verdict.ACCEPT -> successPage
                            Verdict.WRONG_STATE -> "Bad request"
                            Verdict.NOT_FOUND -> "Not found"
                        }
                        val status = when (verdict) {
                            Verdict.ACCEPT -> "200 OK"
                            Verdict.WRONG_STATE -> "400 Bad Request"
                            Verdict.NOT_FOUND -> "404 Not Found"
                        }
                        s.getOutputStream().apply {
                            write(
                                ("HTTP/1.1 $status\r\nContent-Type: text/html; charset=utf-8\r\n" +
                                    "Content-Length: ${body.toByteArray().size}\r\nConnection: close\r\n\r\n$body")
                                    .toByteArray(),
                            )
                            flush()
                        }
                        if (ok) return@withTimeout callback.toUri()
                    }
                }
                @Suppress("UNREACHABLE_CODE")
                error("unreachable")
            }
        }
    } finally {
        runCatching { server.close() }
    }

    /**
     * Reads the request line, then the headers up to the blank line (closing with unread input makes
     * some stacks reset the connection, losing the page). The whole request must arrive within
     * [REQUEST_DEADLINE_MS], in lines of at most [MAX_LINE_BYTES] and [MAX_HEADER_LINES] headers;
     * otherwise what was read so far is used (the request line is enough) or "" when there is none.
     */
    internal fun readRequest(socket: java.net.Socket, deadlineMs: Long = REQUEST_DEADLINE_MS): String {
        val input = socket.getInputStream().buffered()
        val deadline = System.nanoTime() + deadlineMs * 1_000_000
        fun readLine(): String? {
            val bytes = java.io.ByteArrayOutputStream()
            while (true) {
                val left = (deadline - System.nanoTime()) / 1_000_000
                if (left <= 0) throw java.net.SocketTimeoutException("request deadline")
                socket.soTimeout = left.toInt().coerceAtLeast(1)
                val b = input.read()
                if (b == -1) return if (bytes.size() == 0) null else bytes.toString(Charsets.UTF_8.name())
                if (b == '\n'.code) return bytes.toString(Charsets.UTF_8.name()).removeSuffix("\r")
                if (bytes.size() >= MAX_LINE_BYTES) throw IOException("line too long")
                bytes.write(b)
            }
        }
        val line = try {
            readLine().orEmpty()
        } catch (_: IOException) {
            return ""
        }
        if (line.isNotEmpty()) {
            try {
                var headers = 0
                while (headers++ < MAX_HEADER_LINES && readLine()?.isNotEmpty() == true) Unit
            } catch (_: IOException) {
                // Headers cut short, too slow or too long: the request line is still enough.
            }
        }
        return line
    }

    private const val REQUEST_DEADLINE_MS = 5_000L
    private const val MAX_LINE_BYTES = 8 * 1024
    private const val MAX_HEADER_LINES = 100

    internal enum class Verdict { ACCEPT, WRONG_STATE, NOT_FOUND }

    /**
     * What to do with one request to the listener. Only a GET on the registered redirect path that
     * carries a code or an error counts (anything else, another app probing the port or a stray
     * browser tab, is a 404); and it must carry [expectedState], or another local app could end the
     * sign-in with a forged `?error=` before Adobe's real redirect arrives.
     */
    internal fun classify(requestLine: String, callback: String, redirectUri: String, expectedState: String): Verdict = when {
        !requestLine.startsWith("GET ") -> Verdict.NOT_FOUND
        !OAuthCallback.matches(callback, redirectUri) || !OAuthCallback.carriesResult(callback) -> Verdict.NOT_FOUND
        OAuthCallback.stateOf(callback) != expectedState -> Verdict.WRONG_STATE
        else -> Verdict.ACCEPT
    }

    data class SuccessPageStrings(
        val title: String = "Signed in",
        val body: String = "You can return to Final(ish).",
        val button: String = "Back to Final(ish)",
    ) {
        companion object {
            fun from(context: android.content.Context): SuccessPageStrings = SuccessPageStrings(
                title = context.getString(dev.finalish.R.string.core_oauth_loopback_title),
                body = context.getString(dev.finalish.R.string.core_oauth_loopback_body),
                button = context.getString(dev.finalish.R.string.core_oauth_loopback_button),
            )
        }
    }

    internal fun escapeHtml(text: String): String = buildString(text.length) {
        for (c in text) {
            when (c) {
                '&' -> append("&amp;")
                '<' -> append("&lt;")
                '>' -> append("&gt;")
                '"' -> append("&quot;")
                '\'' -> append("&#39;")
                else -> append(c)
            }
        }
    }

    internal fun successHtml(
        returnScheme: String = BuildConfig.APPLICATION_ID,
        strings: SuccessPageStrings = SuccessPageStrings(),
    ): String {
        val returnUrl = "$returnScheme://auth-done"
        val title = escapeHtml(strings.title)
        val body = escapeHtml(strings.body)
        val button = escapeHtml(strings.button)
        return """
            <!doctype html><html><head><meta name="viewport" content="width=device-width,initial-scale=1">
            <style>body{background:#0A0A0E;color:#F4F4F8;font-family:sans-serif;display:flex;min-height:100vh;
            align-items:center;justify-content:center;margin:0;text-align:center}
            a{display:inline-block;margin-top:24px;padding:14px 28px;border-radius:14px;background:#7C6CFF;
            color:#fff;text-decoration:none;font-weight:600}</style></head>
            <body><div><h2>$title</h2><p>$body</p>
            <a href="$returnUrl">$button</a></div>
            <script>setTimeout(function(){location.href='$returnUrl'},300)</script></body></html>
        """.trimIndent()
    }
}
