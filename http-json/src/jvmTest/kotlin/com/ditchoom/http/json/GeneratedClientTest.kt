package com.ditchoom.http.json

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.managed
import com.ditchoom.http.HttpFailure
import com.ditchoom.http.client.Authority
import com.ditchoom.http.client.Bodies
import com.ditchoom.http.client.Http
import com.ditchoom.http.client.HttpException
import com.ditchoom.http.client.body
import com.ditchoom.sansio.call.CallResult
import com.ditchoom.socket.ClientSocket
import com.ditchoom.socket.TransportConfig
import com.ditchoom.socket.sansio.transport
import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import java.net.InetAddress
import java.net.InetSocketAddress
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.Executors
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

/**
 * The generated client against a real HTTP/1.1 server (the JDK's) over a real TCP socket: what the processor writes,
 * the pool and the codecs, end to end. Every request the server saw is recorded with the connection it came on.
 */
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
    private val http =
        Http(
            ClientSocket.transport(server.address.port, "127.0.0.1", TransportConfig()),
            Authority("127.0.0.1:${server.address.port}"),
            BufferFactory.managed(),
        )
    private val api = ItemApi(http, Json)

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
        http.close()
        server.stop(0)
        pool.shutdownNow()
    }

    @Test
    fun aGeneratedStreamHandsEveryPieceToASlowHandlerInOrderAndReusesTheConnection() =
        runBlocking {
            val size = 4 * 1024 * 1024
            var at = 0
            var pieces = 0
            val result =
                api.export(size) { chunk ->
                    while (chunk.hasRemaining()) {
                        assertEquals((at % 251).toByte(), chunk.readByte(), "byte $at")
                        at++
                    }
                    // A slow consumer for the first pieces: the server is held back, nothing is lost or reordered.
                    if (pieces++ < 32) delay(2)
                }
            assertIs<CallResult.Ok<Unit>>(result)
            assertEquals(size, at)
            assertTrue(pieces > 1, "the content arrived in pieces, each handed over as it came")
            assertEquals("seven", api.item(7).name)
            val requests = seen.toList()
            assertEquals(requests[0].connection, requests[1].connection, "a stream read whole leaves the connection reusable")
        }

    @Test
    fun aGeneratedGetDecodesJsonAndReusesTheConnection() =
        runBlocking {
            val first = api.item(7)
            assertEquals("seven", first.name)
            val second = api.item(7)
            assertEquals(7, second.id)
            val requests = seen.toList()
            assertEquals(listOf("GET /items/7", "GET /items/7"), requests.map { "${it.method} ${it.target}" })
            assertEquals(requests[0].connection, requests[1].connection, "the second call reused the first connection")
            assertEquals(listOf("127.0.0.1:${server.address.port}"), requests[0].fields["host"])
        }

    @Test
    fun queryRepeatsAndFieldsReachTheServerEncoded() =
        runBlocking {
            assertEquals("found", api.search("a b&c", listOf("x", "ü"), "t-1"))
            val r = seen.single()
            assertEquals("/search?q=a%20b%26c&tag=x&tag=%C3%BC", r.target)
            assertEquals(listOf("t-1"), r.fields["x-trace"])
        }

    @Test
    fun aPostEncodesJsonWithItsStaticField() =
        runBlocking {
            val made = api.create(NewItem("made"))
            assertIs<CallResult.Ok<Item>>(made)
            assertEquals(8, made.value.id)
            val r = seen.single()
            assertEquals("POST", r.method)
            assertEquals("""{"name":"made"}""", r.body)
            assertEquals(listOf("application/json"), r.fields["content-type"])
            assertEquals(listOf("application/json"), r.fields["accept"])
        }

    @Test
    fun aNotFoundIsATypedRefusalWithItsBodyOnDemand() =
        runBlocking {
            val result = api.itemResult(9)
            assertIs<CallResult.Failed<HttpFailure>>(result)
            val refused = assertIs<HttpFailure.Rejected.Refused>(result.failure)
            assertEquals(404, refused.status.code)
            assertEquals("""{"error":"no item"}""", refused.body(Bodies.Text, http.buffers))
            val thrown = runCatching { api.item(9) }.exceptionOrNull()
            val e = assertIs<HttpException>(thrown)
            assertIs<HttpFailure.Rejected.Refused>(e.reason)
            Unit
        }

    @Test
    fun aUnitMethodReadsANoContentAnswer() =
        runBlocking {
            api.ping()
            api.ping()
            assertTrue(seen.all { it.target == "/ping" })
            Unit
        }
}
