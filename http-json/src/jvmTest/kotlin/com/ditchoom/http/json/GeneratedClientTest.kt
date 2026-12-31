package com.ditchoom.http.json

import com.ditchoom.address.Dial
import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.managed
import com.ditchoom.http.AnsweredNo
import com.ditchoom.http.Origin
import com.ditchoom.http.api.HttpResult
import com.ditchoom.http.client.Bodies
import com.ditchoom.http.client.body
import com.ditchoom.http.client.http
import com.ditchoom.io.readEach
import com.ditchoom.outcome.Failure
import com.ditchoom.outcome.Outcome
import com.ditchoom.outcome.getOrElse
import com.ditchoom.tcp.ClientTls
import com.ditchoom.tcp.TcpConnection
import com.ditchoom.tcp.transport
import com.ditchoom.transport.ConnectionScope
import com.ditchoom.transport.Shutdown
import com.ditchoom.transport.TransportConfig
import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import java.net.InetAddress
import java.net.InetSocketAddress
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.Executors
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * The generated client against a real HTTP/1.1 server (the JDK's) over a real TCP socket: what the processor writes,
 * the pool and the codecs, end to end. Every request the server saw is recorded with the connection it came on.
 */
@OptIn(com.ditchoom.io.ExperimentalIoApi::class)
class GeneratedClientTest {
    private class Seen(
        val method: String,
        val target: String,
        val fields: Map<String, List<String>>,
        val body: String,
        val connection: String,
    )

    private val seen = ConcurrentLinkedQueue<Seen>()
    private val pool = Executors.newFixedThreadPool(4)
    private val server =
        HttpServer.create(InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0).apply {
            executor = pool
            createContext("/") { ex -> answer(ex) }
            start()
        }
    private val owner = ConnectionScope(CoroutineScope(SupervisorJob()))
    private val http =
        owner.http(
            TcpConnection.transport(Dial("127.0.0.1", server.address.port), ClientTls.Plaintext, config = TransportConfig.Default),
            Origin.Http("127.0.0.1", server.address.port),
            BufferFactory.managed(),
        )
    private val api = ItemApi(http, Json)

    private fun <T> Outcome<T, Failure>.value(): T = getOrElse { error("expected a value: $it") }

    private fun answer(ex: HttpExchange) {
        val body = ex.requestBody.readBytes().decodeToString()
        seen +=
            Seen(
                ex.requestMethod,
                ex.requestURI.rawPath + (ex.requestURI.rawQuery?.let { "?$it" } ?: ""),
                ex.requestHeaders.mapKeys { it.key.lowercase() },
                body,
                ex.remoteAddress.toString(),
            )
        if (ex.requestURI.rawPath == "/export") return export(ex)
        val (status, text) =
            when {
                ex.requestURI.rawPath == "/items/7" -> 200 to """{"id":7,"name":"seven"}"""
                ex.requestURI.rawPath == "/items" && ex.requestMethod == "POST" -> 201 to """{"id":8,"name":"made"}"""
                ex.requestURI.rawPath == "/search" -> 200 to "found"
                ex.requestURI.rawPath == "/ping" -> 204 to ""
                else -> 404 to """{"error":"no item"}"""
            }
        val bytes = text.encodeToByteArray()
        ex.responseHeaders.add("content-type", "application/json")
        ex.sendResponseHeaders(status, if (bytes.isEmpty()) -1 else bytes.size.toLong())
        if (bytes.isNotEmpty()) ex.responseBody.use { it.write(bytes) } else ex.close()
    }

    /** `size` bytes of `i % 251`, chunked, written 16 KiB at a time. */
    private fun export(ex: HttpExchange) {
        val size =
            ex.requestURI.rawQuery
                .substringAfter("size=")
                .toInt()
        ex.sendResponseHeaders(200, 0)
        ex.responseBody.use { out ->
            val block = ByteArray(16 * 1024)
            var at = 0
            while (at < size) {
                val n = minOf(block.size, size - at)
                for (i in 0 until n) block[i] = ((at + i) % 251).toByte()
                out.write(block, 0, n)
                at += n
            }
        }
    }

    @AfterTest
    fun stop() {
        runBlocking { owner.shutdown(Shutdown.Immediate) }
        server.stop(0)
        pool.shutdownNow()
    }

    @Test
    fun aGeneratedMethodLendsTheContentToABlockPieceByPieceInOrderAndReusesTheConnection() =
        runBlocking {
            val size = 4 * 1024 * 1024
            var at = 0
            var pieces = 0
            val result =
                api.export(size) {
                    body.readEach {
                        while (remaining > 0) {
                            assertEquals((at % 251).toByte(), readByte(), "byte $at")
                            at++
                        }
                        pieces++
                    }
                    at
                }
            assertEquals(size, (result as HttpResult.Success).value)
            assertEquals(size, at)
            assertTrue(pieces > 1, "the content arrived in pieces, each handed over as it came")
            assertEquals("seven", api.item(7).value().name)
            val requests = seen.toList()
            assertEquals(requests[0].connection, requests[1].connection, "a stream read whole leaves the connection reusable")
        }

    @Test
    fun aGeneratedGetDecodesJsonAndReusesTheConnection() =
        runBlocking {
            val first = api.item(7).value()
            assertEquals("seven", first.name)
            val second = api.item(7).value()
            assertEquals(7, second.id)
            val requests = seen.toList()
            assertEquals(listOf("GET /items/7", "GET /items/7"), requests.map { "${it.method} ${it.target}" })
            assertEquals(requests[0].connection, requests[1].connection, "the second call reused the first connection")
            assertEquals(listOf("127.0.0.1:${server.address.port}"), requests[0].fields["host"])
        }

    @Test
    fun queryRepeatsAndFieldsReachTheServerEncoded() =
        runBlocking {
            assertEquals("found", api.search("a b&c", listOf("x", "ü"), "t-1").value())
            val r = seen.single()
            assertEquals("/search?q=a%20b%26c&tag=x&tag=%C3%BC", r.target)
            assertEquals(listOf("t-1"), r.fields["x-trace"])
        }

    @Test
    fun aPostEncodesJsonWithItsStaticField() =
        runBlocking {
            val made = api.create(NewItem("made")).value()
            assertEquals(8, made.id)
            val r = seen.single()
            assertEquals("POST", r.method)
            assertEquals("""{"name":"made"}""", r.body)
            assertEquals(listOf("application/json"), r.fields["content-type"])
            assertEquals(listOf("application/json"), r.fields["accept"])
        }

    @Test
    fun aNotFoundIsATypedRefusalWithItsBodyOnDemand() =
        runBlocking {
            val shown =
                api.item(9).fold(
                    ok = { it.name },
                    no = { why -> "${(why as AnsweredNo).status} ${why.evidence.body(Bodies.Text, http.buffers).value()}" },
                )
            assertEquals("""404 {"error":"no item"}""", shown)
        }

    @Test
    fun aUnitMethodReadsANoContentAnswer() =
        runBlocking {
            api.ping().value()
            api.ping().value()
            assertTrue(seen.all { it.target == "/ping" })
            Unit
        }
}
