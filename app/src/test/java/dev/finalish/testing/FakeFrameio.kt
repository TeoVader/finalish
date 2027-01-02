package dev.finalish.testing

import dev.finalish.core.data.FrameioRepository
import dev.finalish.core.data.JsonCache
import dev.finalish.core.network.Network
import java.io.File
import java.util.concurrent.AbstractExecutorService
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.Dispatcher
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody

/**
 * A Frame.io API answered from canned JSON, for ViewModel tests: [on] sets the answer to
 * "METHOD path" (path after /v4/, no query), anything else is a 404. By default calls run on the
 * calling thread ([DirectExecutor]), so a ViewModel on an unconfined dispatcher finishes its work
 * before the call returns. Set [async] to `true` when a test blocks inside [duringCall] so OkHttp
 * runs requests on a daemon worker pool instead of stalling the caller thread.
 */
class FakeFrameio(cacheDir: File, async: Boolean = false) {
    private val routes = ConcurrentHashMap<String, Pair<Int, String>>()
    private val unreachable = ConcurrentHashMap.newKeySet<String>()
    /** Every request made, as "METHOD path". */
    val calls = mutableListOf<String>()
    /** The body of every request that had one, as "METHOD path" to the JSON sent. */
    val bodies = mutableListOf<Pair<String, String>>()
    /** Every request's headers, as "METHOD path" to its OkHttp headers. */
    val headers = mutableListOf<Pair<String, okhttp3.Headers>>()

    /** Answers [route] from now on, also after [offline]. */
    fun on(route: String, json: String, code: Int = 200) {
        routes[route] = code to json
        unreachable -= route
    }

    /** [route] fails with an IOException, as with no connection. */
    fun offline(route: String) {
        unreachable += route
    }

    /** Runs inside every request before it's answered, with its "METHOD path": acts while a call is in flight. */
    @Volatile var duringCall: ((String) -> Unit)? = null

    private val executor = if (async) {
        Executors.newCachedThreadPool { r -> Thread(r, "fake-frameio-okhttp").apply { isDaemon = true } }
    } else {
        DirectExecutor()
    }

    private val client = OkHttpClient.Builder()
        .dispatcher(Dispatcher(executor))
        .addInterceptor { chain ->
            val req = chain.request()
            val key = "${req.method} ${req.url.encodedPath.removePrefix("/v4/")}"
            synchronized(calls) { calls += key }
            synchronized(headers) { headers += key to req.headers }
            req.body?.let { b -> val buf = okio.Buffer(); b.writeTo(buf); synchronized(bodies) { bodies += key to buf.readUtf8() } }
            duringCall?.invoke(key)
            if (key in unreachable) throw java.io.IOException("offline")
            val (code, body) = routes[key] ?: (404 to """{"errors":[{"detail":"Not found"}]}""")
            Response.Builder()
                .request(req)
                .protocol(Protocol.HTTP_1_1)
                .code(code)
                .message("fake")
                .body(body.toResponseBody("application/json".toMediaType()))
                .build()
        }
        .build()

    val api = Network.api(client)
    val repository = FrameioRepository(api, JsonCache(cacheDir), client)

    fun shutdown() {
        client.dispatcher.executorService.shutdownNow()
    }

    companion object {
        /** A list response: `{"data": [...], "links": {"next": null}}`. */
        fun page(vararg items: String) = """{"data":[${items.joinToString(",")}],"links":{"next":null}}"""
        fun data(item: String) = """{"data":$item}"""
    }
}

/** Runs each task right away on the submitting thread. */
private class DirectExecutor : AbstractExecutorService() {
    @Volatile private var shut = false
    override fun execute(command: Runnable) = command.run()
    override fun shutdown() { shut = true }
    override fun shutdownNow(): MutableList<Runnable> { shut = true; return mutableListOf() }
    override fun isShutdown() = shut
    override fun isTerminated() = shut
    override fun awaitTermination(timeout: Long, unit: TimeUnit) = true
}

/** The first value of [flow] that matches, waiting at most a few seconds (some work runs on other dispatchers). */
fun <T> awaitValue(flow: Flow<T>, predicate: (T) -> Boolean): T =
    runBlocking { withTimeout(5_000) { flow.first(predicate) } }
