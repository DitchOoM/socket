package com.ditchoom.http.okhttp

import com.ditchoom.http.client.HttpClient
import com.ditchoom.http.client.HttpSettings
import com.ditchoom.http.client.httpClient
import com.ditchoom.transport.ConnectionScope
import com.ditchoom.transport.Shutdown
import com.ditchoom.transport.TransportConfig
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import mockwebserver3.Dispatcher
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import mockwebserver3.RecordedRequest
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.concurrent.thread

/** One of our HTTP clients, and servers that run on threads of their own: nothing of a server waits for a pool that a test holds. */
class Http1Rig(
    settings: HttpSettings = HttpSettings.Default,
) : AutoCloseable {
    private val scope = CoroutineScope(SupervisorJob())
    private val owner = ConnectionScope(scope, TransportConfig.Default)
    private val closing = CopyOnWriteArrayList<AutoCloseable>()
    val http: HttpClient = owner.httpClient(settings)

    /** OkHttp's own test server on loopback, answering with [answer]. */
    fun mock(
        protocol: Protocol = Protocol.HTTP_1_1,
        secured: MockWebServer.() -> Unit = {},
        answer: (RecordedRequest) -> MockResponse,
    ): MockWebServer {
        val server = MockWebServer()
        server.protocols = if (protocol == Protocol.HTTP_2) listOf(protocol, Protocol.HTTP_1_1) else listOf(protocol)
        server.secured()
        server.dispatcher =
            object : Dispatcher() {
                override fun dispatch(request: RecordedRequest) = answer(request)
            }
        server.start(InetAddress.getByName("127.0.0.1"), 0)
        closing += AutoCloseable { server.close() }
        return server
    }

    /** A server that answers each connection with [serve], given the connection's number from 1. */
    fun raw(serve: RawPeer.(Int) -> Unit): RawServer = RawServer(serve).also { closing += it }

    override fun close() {
        closing.forEach { it.close() }
        runBlocking {
            // At once: a call that hangs is the test's finding, and is not waited for here.
            http.shutdown(Shutdown.Immediate).let { }
            owner.shutdown()
        }
        scope.cancel()
    }
}

/** A connection of a [RawServer]: reads request heads (and a content of a declared length), writes what it is told. */
class RawPeer(
    private val socket: Socket,
    private val heads: MutableList<String>,
) {
    /** The next request's first line, or false when the client closed. */
    fun request(): Boolean {
        val head = StringBuilder()
        while (!head.endsWith("\r\n\r\n")) {
            val c = socket.getInputStream().read()
            if (c < 0) return false
            head.append(c.toChar())
        }
        val length =
            Regex("(?i)content-length: (\\d+)")
                .find(head)
                ?.groupValues
                ?.get(1)
                ?.toInt() ?: 0
        repeat(length) { socket.getInputStream().read() }
        heads += head.lines().first()
        return true
    }

    fun say(text: String) {
        socket.getOutputStream().write(text.toByteArray(Charsets.UTF_8))
        socket.getOutputStream().flush()
    }
}

class RawServer(
    private val serve: RawPeer.(Int) -> Unit,
) : AutoCloseable {
    private val server = ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"))

    /** The request lines that arrived, in order. */
    val heads = CopyOnWriteArrayList<String>()
    val url: String get() = "http://127.0.0.1:${server.localPort}/"

    init {
        thread(isDaemon = true) {
            var number = 0
            while (true) {
                val socket =
                    try {
                        server.accept()
                    } catch (_: java.io.IOException) {
                        return@thread
                    }
                val mine = ++number
                thread(isDaemon = true) {
                    socket.use {
                        try {
                            RawPeer(it, heads).serve(mine)
                        } catch (_: java.io.IOException) {
                            // The client left.
                        }
                    }
                }
            }
        }
    }

    override fun close() = server.close()
}

fun http1(configure: OkHttpClient.Builder.() -> Unit = {}): OkHttpClient =
    OkHttpClient
        .Builder()
        .protocols(listOf(Protocol.HTTP_1_1))
        .apply(configure)
        .build()

fun get(
    url: String,
    configure: Request.Builder.() -> Unit = {},
): Request =
    Request
        .Builder()
        .url(url)
        .apply(configure)
        .build()

fun OkHttpClient.text(request: Request): String = newCall(request).execute().use { it.body.string() }
