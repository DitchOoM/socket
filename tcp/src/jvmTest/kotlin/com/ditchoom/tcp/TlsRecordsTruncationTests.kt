package com.ditchoom.tcp

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.managed
import com.ditchoom.buffer.readString
import com.ditchoom.tcp.internal.seat.Whose
import com.ditchoom.transport.LocalStall
import com.ditchoom.transport.SSLSocketException
import com.ditchoom.transport.SocketClosedException
import com.ditchoom.transport.SocketTimeoutException
import com.ditchoom.transport.TimeoutContext
import kotlinx.coroutines.runBlocking
import org.conscrypt.Conscrypt
import java.nio.ByteBuffer
import java.security.cert.X509Certificate
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLEngine
import javax.net.ssl.SSLEngineResult.HandshakeStatus
import javax.net.ssl.X509TrustManager
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration

/**
 * [TlsRecords] over a TLS stream of two records and close_notify, cut at every byte by a FIN and by a RST, through JSSE
 * (the JVM) and Conscrypt (Android's engine), TLS 1.2 and 1.3, the bytes arriving at once and one at a time. Every record
 * that came whole is returned; then the stream ends cleanly only if its close_notify came, and fails the same way on every
 * read after otherwise.
 */
class TlsRecordsTruncationTests {
    private class Wire(
        val client: SSLEngine,
        /** The first record, the second, the close_notify. */
        val records: List<ByteArray>,
    )

    private enum class Cut { Fin, Rst }

    /** How the bytes arrive: together, one at a time, or one at a time with a read's deadline passing before each. */
    private enum class Arriving(
        val chunk: Int,
    ) {
        Together(Int.MAX_VALUE),
        OneByOne(1),
        OneByOnePastDeadlines(1),
    }

    private val engines =
        listOf("JSSE" to { SSLContext.getInstance("TLS") }, "Conscrypt" to { SSLContext.getInstance("TLS", Conscrypt.newProvider()) })

    private fun everyEngine(block: (where: String, wire: () -> Wire) -> Unit) {
        for ((name, context) in engines) {
            for (version in listOf("TLSv1.2", "TLSv1.3")) {
                block("$name $version") {
                    val client = context().apply { init(null, arrayOf(TrustAll), null) }.createSSLEngine("localhost", 443)
                    val server = testServerTlsContext().createSSLEngine()
                    client.useClientMode = true
                    server.useClientMode = false
                    client.enabledProtocols = arrayOf(version)
                    handshake(client, server)
                    val first = seal(server, FIRST)
                    val second = seal(server, SECOND)
                    server.closeOutbound()
                    Wire(client, listOf(first, second, seal(server, "")))
                }
            }
        }
    }

    /** The stream [bytes] read to its end [end] through [TlsRecords]: what each read gave until two in a row gave no data. */
    private fun read(
        client: SSLEngine,
        bytes: ByteArray,
        arriving: Arriving,
        end: () -> Throwable,
    ): List<String> =
        runBlocking {
            val source = ByteBuffer.wrap(bytes)
            var inTime = true
            val records =
                TlsRecords(
                    client,
                    rawRead = { into, _ ->
                        if (arriving == Arriving.OneByOnePastDeadlines) inTime = !inTime
                        if (!inTime) throw SocketTimeoutException(TimeoutContext.Read(Duration.ZERO), LocalStall.Unsupported)
                        if (!source.hasRemaining()) throw end()
                        val n = minOf(arriving.chunk, source.remaining(), into.byteBuffer.remaining())
                        repeat(n) { into.byteBuffer.put(source.get()) }
                        n
                    },
                    rawWrite = { _, _ -> error("nothing is written here") },
                    bufferFactory = BufferFactory.managed(),
                    plaintexts = plaintextsOf(BufferFactory.managed()),
                    ciphertextBytes = RECORD_ROOM,
                )
            val text = StringBuilder()
            val ends = ArrayList<String>()
            while (ends.size < 2) {
                try {
                    val read = records.unwrap(Duration.INFINITE, Whose.Callers)
                    if (read.remaining() == 0) {
                        ends += "end"
                    } else {
                        assertTrue(ends.isEmpty(), "data after $ends")
                        text.append(read.readString(read.remaining()))
                    }
                } catch (_: SocketTimeoutException) {
                    // Nothing yet: read on.
                } catch (e: SocketClosedException) {
                    ends += e.javaClass.simpleName
                }
            }
            listOf(text.toString()) + ends
        }

    @Test
    fun aStreamCutAtAnyByteGivesItsWholeRecordsThenFailsForGood() {
        var cases = 0
        everyEngine { engine, wire ->
            val length = wire().records.sumOf { it.size }
            for (cut in 0..length) {
                for (how in Cut.entries) {
                    for (arriving in Arriving.entries) {
                        val w = wire()
                        val bytes = w.records.reduce(ByteArray::plus).copyOf(cut)
                        val (one, two) = w.records.map { it.size }
                        val text = (if (cut >= one) FIRST else "") + (if (cut >= one + two) SECOND else "")
                        val end =
                            when {
                                cut == bytesOf(w) -> "end"
                                how == Cut.Fin -> "EndUnconfirmed"
                                else -> "ConnectionReset"
                            }
                        val got =
                            read(w.client, bytes, arriving) {
                                when (how) {
                                    Cut.Fin -> SocketClosedException.EndOfStream()
                                    Cut.Rst -> SocketClosedException.ConnectionReset("reset")
                                }
                            }
                        assertEquals(listOf(text, end, end), got, "$engine, $how at byte $cut of $length, $arriving")
                        cases++
                    }
                }
            }
        }
        println("TLS CUTS: $cases")
    }

    /** Our close sealed our close_notify and then the peer's FIN came without its own: still not a clean end. */
    @Test
    fun ourCloseJustBeforeTheRawEndDoesNotMakeItClean() =
        everyEngine { engine, wire ->
            val cases =
                listOf(
                    SocketClosedException.EndOfStream() to "EndUnconfirmed",
                    SocketClosedException.General("Socket closed during read") to "General",
                )
            for ((raw, end) in cases) {
                val w = wire()
                val got =
                    read(w.client, w.records[0], Arriving.Together) {
                        w.client.closeOutbound()
                        raw
                    }
                assertEquals(listOf(FIRST, end, end), got, engine)
            }
        }

    /** After our own close_notify (a half-close) the peer's still ends the stream cleanly. */
    @Test
    fun thePeersCloseNotifyAfterOursIsACleanEnd() =
        everyEngine { engine, wire ->
            val w = wire()
            w.client.closeOutbound()
            val got = read(w.client, w.records.reduce(ByteArray::plus), Arriving.Together) { error("read past close_notify") }
            assertEquals(listOf(FIRST + SECOND, "end", "end"), got, engine)
        }

    /** A record that fails its check: the engine calls its inbound done, yet no later read is a clean end. */
    @Test
    fun aRecordThatFailsItsCheckFailsEveryReadAfter() =
        everyEngine { engine, wire ->
            val w = wire()
            val bad = w.records[0].also { it[it.size - 1] = (it[it.size - 1] + 1).toByte() }
            val records =
                TlsRecords(
                    w.client,
                    rawRead = { into, _ ->
                        into.byteBuffer.put(bad)
                        bad.size
                    },
                    rawWrite = { _, _ -> error("nothing is written here") },
                    bufferFactory = BufferFactory.managed(),
                    plaintexts = plaintextsOf(BufferFactory.managed()),
                    ciphertextBytes = RECORD_ROOM,
                )
            runBlocking {
                repeat(2) {
                    val read = runCatching { records.unwrap(Duration.INFINITE, Whose.Callers) }
                    assertTrue(read.exceptionOrNull() is SSLSocketException, "$engine, read $it: $read")
                }
            }
        }

    private fun bytesOf(wire: Wire) = wire.records.sumOf { it.size }

    private fun seal(
        server: SSLEngine,
        text: String,
    ): ByteArray {
        val out = ByteBuffer.allocate(server.session.packetBufferSize)
        server.wrap(ByteBuffer.wrap(text.toByteArray()), out)
        out.flip()
        return ByteArray(out.remaining()).also { out.get(it) }
    }

    private fun handshake(
        client: SSLEngine,
        server: SSLEngine,
    ) {
        client.beginHandshake()
        server.beginHandshake()
        val toServer = ByteBuffer.allocate(1 shl 17)
        val toClient = ByteBuffer.allocate(1 shl 17)
        val sink = ByteBuffer.allocate(1 shl 17)

        fun open(
            engine: SSLEngine,
            inbound: ByteBuffer,
        ): Boolean {
            inbound.flip()
            val consumed = engine.unwrap(inbound, sink).bytesConsumed()
            inbound.compact()
            return consumed > 0
        }

        fun step(
            engine: SSLEngine,
            inbound: ByteBuffer,
            outbound: ByteBuffer,
        ) {
            while (true) {
                when (engine.handshakeStatus) {
                    HandshakeStatus.NEED_TASK -> while (true) engine.delegatedTask?.run() ?: break
                    HandshakeStatus.NEED_WRAP -> engine.wrap(ByteBuffer.allocate(0), outbound)
                    HandshakeStatus.NOT_HANDSHAKING -> return
                    else -> if (!open(engine, inbound)) return
                }
            }
        }
        var rounds = 0
        while (client.handshakeStatus != HandshakeStatus.NOT_HANDSHAKING || server.handshakeStatus != HandshakeStatus.NOT_HANDSHAKING) {
            step(client, toClient, toServer)
            step(server, toServer, toClient)
            check(++rounds < 20) { "no handshake: client ${client.handshakeStatus}, server ${server.handshakeStatus}" }
        }
        // The server's tickets.
        while (toClient.position() > 0 && open(client, toClient)) Unit
    }

    private object TrustAll : X509TrustManager {
        override fun checkClientTrusted(
            chain: Array<out X509Certificate>?,
            authType: String?,
        ) = Unit

        override fun checkServerTrusted(
            chain: Array<out X509Certificate>?,
            authType: String?,
        ) = Unit

        override fun getAcceptedIssuers(): Array<X509Certificate> = arrayOf()
    }

    private companion object {
        const val FIRST = "first"
        const val SECOND = "the second one"
    }
}
