package com.ditchoom.http.json

import com.ditchoom.address.Dial
import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.managed
import com.ditchoom.http.Method
import com.ditchoom.http.Origin
import com.ditchoom.http.client.Bodies
import com.ditchoom.http.client.BodyEncoder
import com.ditchoom.http.client.Route
import com.ditchoom.http.client.http
import com.ditchoom.sansio.call.ReplaySafety
import com.ditchoom.tcp.ClientTls
import com.ditchoom.tcp.TcpConnection
import com.ditchoom.tcp.transport
import com.ditchoom.transport.ConnectionScope
import com.ditchoom.transport.Shutdown
import com.ditchoom.transport.TransportConfig
import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withContext
import java.net.InetAddress
import java.net.InetSocketAddress
import java.util.concurrent.Executors
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

/**
 * A call made from a main thread (Android's, a desktop UI's) never runs a codec there: a large request body is encoded on the
 * client's own dispatcher, and its response is decoded there too.
 */
class MainThreadSafetyTest {
    @Test
    fun aRequestBodyIsEncodedOffTheMainThread() {
        val pool = Executors.newFixedThreadPool(2)
        val server =
            HttpServer.create(InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0).apply {
                executor = pool
                createContext("/") { ex ->
                    ex.requestBody.readBytes()
                    ex.sendResponseHeaders(204, -1)
                    ex.close()
                }
                start()
            }
        val mainExecutor = Executors.newSingleThreadExecutor { Thread(it, "fake-main") }
        Dispatchers.setMain(mainExecutor.asCoroutineDispatcher())
        val owner = ConnectionScope(CoroutineScope(SupervisorJob()))
        val http =
            owner.http(
                TcpConnection.transport(Dial("127.0.0.1", server.address.port), ClientTls.Plaintext, config = TransportConfig.Default),
                Origin.Http("127.0.0.1", server.address.port),
                BufferFactory.managed(),
            )
        try {
            val big = "x".repeat(2_000_000)
            var encodedOn = ""
            val encoder =
                object : BodyEncoder<String> {
                    override val contentType: String = "text/plain"

                    override fun encode(
                        value: String,
                        buffers: BufferFactory,
                    ): ReadBuffer {
                        encodedOn = Thread.currentThread().name
                        return Bodies.PlainText.encode(value, buffers)
                    }
                }
            val callerOn =
                runBlocking {
                    withContext(Dispatchers.Main) {
                        http
                            .call(Route(Method.Post, ReplaySafety.Unsafe)) {
                                path("/upload")
                                body(encoder, big)
                            }.read(Bodies.Discard)
                        Thread.currentThread().name
                    }
                }
            assertTrue(callerOn.startsWith("fake-main"), "the call was made from the main thread: $callerOn")
            assertFalse(encodedOn.startsWith("fake-main"), "a large request body was encoded on the main thread: $encodedOn")
            assertNotEquals("", encodedOn, "the encoder ran")
        } finally {
            runBlocking { owner.shutdown(Shutdown.Immediate) }
            Dispatchers.resetMain()
            mainExecutor.shutdownNow()
            server.stop(0)
            pool.shutdownNow()
        }
    }
}
