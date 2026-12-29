package dev.finalish.core.auth

import dev.finalish.core.auth.LoopbackReceiver.Verdict
import java.net.ServerSocket
import java.net.Socket
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = android.app.Application::class)
class LoopbackReceiverTest {
    private val redirect = "http://127.0.0.1:8765/callback"

    private fun verdict(path: String, method: String = "GET") =
        LoopbackReceiver.classify("$method $path HTTP/1.1", "http://127.0.0.1:8765$path", redirect, "s1")

    @Test fun `the callback with the expected state is accepted`() {
        assertEquals(Verdict.ACCEPT, verdict("/callback?code=c&state=s1"))
        assertEquals(Verdict.ACCEPT, verdict("/callback?error=access_denied&state=s1"))
    }

    @Test fun `a callback with another state or none is refused`() {
        assertEquals(Verdict.WRONG_STATE, verdict("/callback?error=access_denied&state=forged"))
        assertEquals(Verdict.WRONG_STATE, verdict("/callback?error=access_denied"))
        assertEquals(Verdict.WRONG_STATE, verdict("/callback?code=c&state="))
    }

    @Test fun `other paths, methods and queries are not found`() {
        assertEquals(Verdict.NOT_FOUND, verdict("/other?code=c&state=s1"))
        assertEquals(Verdict.NOT_FOUND, verdict("/callback?code=c&state=s1", method = "POST"))
        assertEquals(Verdict.NOT_FOUND, verdict("/callback?state=s1"))
        assertEquals(Verdict.NOT_FOUND, verdict("/favicon.ico"))
    }

    @Test fun `a forged callback is answered 400 and the listener waits for the real one`() = runBlocking {
        val port = ServerSocket(0).use { it.localPort }
        val uri = "http://127.0.0.1:$port/callback"
        val waiting = async(Dispatchers.IO) { LoopbackReceiver.awaitRedirect(uri, "s1", timeoutMs = 20_000) }
        val forged = withContext(Dispatchers.IO) { get(port, "/callback?error=access_denied&state=forged") }
        assertEquals("HTTP/1.1 400 Bad Request", forged)
        assertFalse(waiting.isCompleted)
        val real = withContext(Dispatchers.IO) { get(port, "/callback?code=abc&state=s1") }
        assertEquals("HTTP/1.1 200 OK", real)
        val result = waiting.await()
        assertEquals("abc", result.getQueryParameter("code"))
        assertEquals("s1", result.getQueryParameter("state"))
    }

    @Test fun `a request trickled slowly is cut off at the deadline`() {
        ServerSocket(0).use { server ->
            Socket("127.0.0.1", server.localPort).use { client ->
                val trickle = Thread {
                    runCatching {
                        val out = client.getOutputStream()
                        out.write("GET /callback HTTP/1.1\r\n".toByteArray()); out.flush()
                        repeat(40) { out.write('a'.code); out.flush(); Thread.sleep(100) }
                    }
                }.apply { start() }
                server.accept().use { s ->
                    val started = System.nanoTime()
                    val line = LoopbackReceiver.readRequest(s, deadlineMs = 1_000)
                    val tookMs = (System.nanoTime() - started) / 1_000_000
                    assertEquals("GET /callback HTTP/1.1", line)
                    assertTrue("took $tookMs ms", tookMs < 2_500)
                }
                trickle.join()
            }
        }
    }

    @Test fun `an oversized request line is dropped`() {
        ServerSocket(0).use { server ->
            Socket("127.0.0.1", server.localPort).use { client ->
                val writer = Thread {
                    runCatching { client.getOutputStream().apply { write(ByteArray(20_000) { 'a'.code.toByte() }); flush() } }
                }.apply { start() }
                server.accept().use { s -> assertEquals("", LoopbackReceiver.readRequest(s, deadlineMs = 2_000)) }
                writer.join()
            }
        }
    }

    @Test fun `open fails immediately with readable error when port is busy and sets reuseAddress`() {
        ServerSocket(0, 1, java.net.InetAddress.getByName("127.0.0.1")).use { occupied ->
            val err = runCatching { LoopbackReceiver.open("http://127.0.0.1:${occupied.localPort}/callback") }.exceptionOrNull()
            assertTrue(err is java.io.IOException)
            assertTrue(err?.message?.contains("${occupied.localPort}") == true)
        }
        val port = ServerSocket(0).use { it.localPort }
        LoopbackReceiver.open("http://127.0.0.1:$port/callback").use { server ->
            assertTrue(server.reuseAddress)
            assertEquals(port, server.localPort)
        }
    }

    @Test fun `success page uses applicationId scheme instead of hardcoded finalish`() {
        val html = LoopbackReceiver.successHtml("dev.finalish.debug")
        assertTrue("dev.finalish.debug://auth-done" in html)
        assertFalse("finalish://auth-done" in html)
    }

    @Test fun `success page renders localized copy and escapes HTML`() {
        val html = LoopbackReceiver.successHtml(
            returnScheme = "dev.finalish.debug",
            strings = LoopbackReceiver.SuccessPageStrings(
                title = "Accesso <ok>",
                body = "Torna & apri \"Final(ish)\"",
                button = "Torna all'app",
            ),
        )
        assertTrue("<h2>Accesso &lt;ok&gt;</h2>" in html)
        assertTrue("<p>Torna &amp; apri &quot;Final(ish)&quot;</p>" in html)
        assertTrue(">Torna all&#39;app</a>" in html)
    }

    @Test fun `awaitRedirect closes server socket even when coroutine is already cancelled`() = runBlocking {
        val port = ServerSocket(0).use { it.localPort }
        val uri = "http://127.0.0.1:$port/callback"
        val server = LoopbackReceiver.open(uri)
        var caught: Throwable? = null
        val job = kotlinx.coroutines.CoroutineScope(Dispatchers.Unconfined).launch {
            kotlin.coroutines.coroutineContext[kotlinx.coroutines.Job]!!.cancel()
            caught = runCatching { LoopbackReceiver.awaitRedirect(server, uri, "s1") }.exceptionOrNull()
        }
        job.join()
        assertTrue(caught is kotlinx.coroutines.CancellationException)
        assertTrue(server.isClosed)
    }

    /** Sends a GET for [path] to the listener (retrying until it is bound) and returns the status line. */
    private fun get(port: Int, path: String): String {
        val deadline = System.currentTimeMillis() + 10_000
        while (true) {
            try {
                Socket("127.0.0.1", port).use { s ->
                    s.getOutputStream().write("GET $path HTTP/1.1\r\nHost: 127.0.0.1\r\n\r\n".toByteArray())
                    s.getOutputStream().flush()
                    return s.getInputStream().bufferedReader().readLine()
                }
            } catch (e: java.net.ConnectException) {
                if (System.currentTimeMillis() > deadline) throw e
                Thread.sleep(50)
            }
        }
    }
}
