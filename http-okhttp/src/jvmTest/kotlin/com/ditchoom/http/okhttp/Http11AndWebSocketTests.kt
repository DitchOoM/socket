package com.ditchoom.http.okhttp

import com.ditchoom.http.client.httpClient
import com.ditchoom.transport.ConnectionScope
import com.ditchoom.transport.TransportConfig
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** HTTP/1.1 against OkHttp's own MockWebServer, and a WebSocket that OkHttp's stack still carries. */
class Http11AndWebSocketTests {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val server = MockWebServer()
    private val http = ConnectionScope(scope, TransportConfig.Default).httpClient()
    private val plain = OkHttpClient.Builder().protocols(listOf(Protocol.HTTP_1_1)).build()
    private val adapted = plain.over(http)

    @AfterTest
    fun end() {
        runBlocking { http.shutdown() }
        scope.cancel()
        server.close()
    }

    private fun both(
        request: () -> Request,
        reply: () -> Unit,
    ): Pair<Seen, Seen> {
        reply()
        val a = plain.newCall(request()).execute().seen()
        reply()
        val b = adapted.newCall(request()).execute().seen()
        val first = server.takeRequest()
        val second = server.takeRequest()
        assertEquals(first.method, second.method)
        assertEquals(first.url.encodedPath + "?" + first.url.encodedQuery, second.url.encodedPath + "?" + second.url.encodedQuery)
        assertEquals(first.body?.utf8(), second.body?.utf8())
        for (name in listOf("x-one", "content-type", "content-length")) assertEquals(first.headers[name], second.headers[name], name)
        return a to b
    }

    @Test
    fun aGetAndAPostOverHttp11() {
        server.start()
        val (a, b) =
            both(
                {
                    Request
                        .Builder()
                        .url(server.url("/path?x=1"))
                        .header("x-one", "1")
                        .build()
                },
                {
                    server.enqueue(
                        MockResponse
                            .Builder()
                            .code(200)
                            .addHeader("x-two", "2")
                            .body("hello")
                            .build(),
                    )
                },
            )
        assertEquals(a, b.copy(url = a.url))
        assertEquals("http/1.1", b.protocol)
        assertEquals("OK", b.message)
        val (c, d) =
            both(
                {
                    Request
                        .Builder()
                        .url(server.url("/post"))
                        .post("abc".toRequestBody("text/plain".toMediaType()))
                        .build()
                },
                {
                    server.enqueue(
                        MockResponse
                            .Builder()
                            .code(201)
                            .body("made")
                            .build(),
                    )
                },
            )
        assertEquals(c.code, d.code)
        assertEquals(c.body, d.body)
    }

    @Test
    fun anErrorStatusOverHttp11KeepsItsText() {
        server.start()
        val (a, b) =
            both({
                Request.Builder().url(server.url("/e")).build()
            }, {
                server.enqueue(
                    MockResponse
                        .Builder()
                        .code(503)
                        .body("busy")
                        .build(),
                )
            })
        assertEquals(a.code, b.code)
        assertEquals(a.body, b.body)
    }

    @Test
    fun aWebSocketStillRunsThroughOkHttpsOwnStack() {
        val received = AtomicReference<String>()
        val done = CountDownLatch(1)
        val closed = CountDownLatch(1)
        server.enqueue(
            MockResponse
                .Builder()
                .webSocketUpgrade(
                    object : WebSocketListener() {
                        override fun onMessage(
                            webSocket: WebSocket,
                            text: String,
                        ) {
                            webSocket.send("echo $text")
                        }

                        override fun onClosing(
                            webSocket: WebSocket,
                            code: Int,
                            reason: String,
                        ) {
                            webSocket.close(code, reason)
                        }
                    },
                ).build(),
        )
        server.start()
        val socket =
            adapted.newWebSocket(
                Request.Builder().url(server.url("/ws")).build(),
                object : WebSocketListener() {
                    override fun onOpen(
                        webSocket: WebSocket,
                        response: Response,
                    ) {
                        webSocket.send("hi")
                    }

                    override fun onMessage(
                        webSocket: WebSocket,
                        text: String,
                    ) {
                        received.set(text)
                        done.countDown()
                    }

                    override fun onClosed(
                        webSocket: WebSocket,
                        code: Int,
                        reason: String,
                    ) = closed.countDown()

                    override fun onFailure(
                        webSocket: WebSocket,
                        t: Throwable,
                        response: Response?,
                    ) = closed.countDown()
                },
            )
        assertTrue(done.await(30, TimeUnit.SECONDS))
        assertEquals("echo hi", received.get())
        socket.close(1000, null)
        assertTrue(closed.await(30, TimeUnit.SECONDS), "the close handshake ended")
    }
}
