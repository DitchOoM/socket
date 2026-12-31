package com.ditchoom.http.json

import com.ditchoom.address.Dial
import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.ByteCount
import com.ditchoom.buffer.ByteOrder
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.managed
import com.ditchoom.http.Origin
import com.ditchoom.http.RetryHint
import com.ditchoom.http.api.HttpResult
import com.ditchoom.http.client.HttpSettings
import com.ditchoom.http.client.http
import com.ditchoom.outcome.OriginalSize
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
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

/**
 * What a result holds after the call belongs to the application, which may keep it for as long as it likes and frees nothing:
 * it is in garbage-collected memory, never in a buffer of the client's own factory (which a pool takes back).
 */
class ResultMemoryTest {
    /** The client's factory, which remembers every buffer it handed out and can take them all back (as a pool does). */
    private class TakesBackFactory : BufferFactory {
        private val handedOut = CopyOnWriteArrayList<PlatformBuffer>()
        override val allocatesNativeMemory: Boolean get() = false

        override fun allocate(
            size: ByteCount,
            byteOrder: ByteOrder,
        ): PlatformBuffer = BufferFactory.managed().allocate(size, byteOrder).also { handedOut += it }

        override fun wrap(
            array: ByteArray,
            byteOrder: ByteOrder,
        ): PlatformBuffer = BufferFactory.managed().wrap(array, byteOrder)

        val count: Int get() = handedOut.size

        /** The pool took everything back: what it handed out reads as zeros from now on. */
        fun takeBackAll() {
            for (b in handedOut) {
                b.resetForWrite()
                for (i in 0 until b.limit()) b.set(i, 0.toByte())
            }
        }
    }

    private val pool = Executors.newFixedThreadPool(2)
    private val server =
        HttpServer.create(InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0).apply {
            executor = pool
            createContext("/") { ex -> answer(ex) }
            start()
        }
    private val factory = TakesBackFactory()
    private val owner = ConnectionScope(CoroutineScope(SupervisorJob()))
    private val http = client(HttpSettings.Default)

    private fun client(settings: HttpSettings) =
        owner.http(
            TcpConnection.transport(Dial("127.0.0.1", server.address.port), ClientTls.Plaintext, config = TransportConfig.Default),
            Origin.Http("127.0.0.1", server.address.port),
            factory,
            settings,
        )

    private fun answer(ex: HttpExchange) {
        ex.requestBody.readBytes()
        val (status, text) =
            when (ex.requestURI.rawPath.substringAfterLast('/')) {
                "11" -> 429 to "slow down"
                "20" -> 409 to "x".repeat(5_000)
                else -> 200 to """{"id":7,"name":"seven"}"""
            }
        if (status == 429) ex.responseHeaders.add("retry-after", "5")
        val bytes = text.encodeToByteArray()
        ex.sendResponseHeaders(status, bytes.size.toLong())
        ex.responseBody.use { it.write(bytes) }
    }

    @AfterTest
    fun stop() {
        runBlocking { owner.shutdown(Shutdown.Immediate) }
        server.stop(0)
        pool.shutdownNow()
    }

    @Test
    fun aKeptFailureHoldsNothingOfTheClientsFactory() =
        runBlocking {
            val kept = ResultApi(http, Json).item(11)
            assertIs<HttpResult.ClientError.TooManyRequests>(kept)
            assertTrue(factory.count > 0, "the call itself drew from the client's factory")
            owner.shutdown(Shutdown.Immediate)
            factory.takeBackAll()
            assertEquals(RetryHint.After(5.seconds).delay, (kept.retryAfter as RetryHint.After).delay)
            assertEquals("slow down", kept.content.decodeToString())
            assertEquals(STATUS_429, kept.head.status.code)
        }

    @Test
    fun theContentOfAFailureKeepsUpToTheCapAndNotTheEvidenceBudget() =
        runBlocking {
            val whole = ResultApi(http, Json).item(20)
            assertIs<HttpResult.ClientError.Conflict>(whole)
            assertEquals(5_000, whole.content.size, "the 1 KiB evidence budget cut a real error body")
            assertEquals(OriginalSize.Exactly(5_000L), whole.content.originalSize)
            val hundred = HttpSettings.Default.withEvidence(HttpSettings.Default.evidence.withPerFailureBytes(100))
            val cut = ResultApi(client(hundred), Json).item(20)
            assertIs<HttpResult.ClientError.Conflict>(cut)
            assertEquals(100, cut.content.size)
            assertTrue(cut.content.truncated)
            assertEquals(OriginalSize.Exactly(5_000L), cut.content.originalSize)
        }

    private companion object {
        const val STATUS_429 = 429
    }
}
