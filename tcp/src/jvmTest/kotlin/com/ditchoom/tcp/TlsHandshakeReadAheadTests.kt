@file:OptIn(com.ditchoom.sansio.ExperimentalSansIoApi::class)

package com.ditchoom.tcp

import com.ditchoom.address.Host
import com.ditchoom.address.Port
import com.ditchoom.buffer.readText
import com.ditchoom.io.Clocks
import com.ditchoom.io.read
import com.ditchoom.io.write
import com.ditchoom.transport.TlsFault
import com.ditchoom.transport.TransportException
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import javax.net.ssl.SSLEngine
import javax.net.ssl.SSLEngineResult
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/**
 * Records that arrive in the same read as the server's last handshake message. A server that writes right after its
 * Finished (a TLS 1.3 server's NewSessionTicket, as Go and OpenSSL send it, or a TLS 1.2 server that speaks first)
 * has those records coalesced with the Finished flight by TCP, so the client's last handshake read holds them too.
 * They must be opened after the handshake, in order: dropped, the next record is opened at the wrong sequence number
 * and fails its MAC check (`bad_record_mac`).
 *
 * The server here is a JSSE engine joined in memory; each flight it writes reaches the client as ONE read, and the
 * flight that ends its handshake carries [FIRST] as well. [SECOND] follows in a read of its own.
 */
class TlsHandshakeReadAheadTests {
    @Test
    fun aRecordInTheFinishedFlightIsReadAfterTheHandshakeOnTls12() = readsBothAfterHandshake("TLSv1.2")

    @Test
    fun aRecordAfterTheHandshakeIsReadOnTls13() = readsBothAfterHandshake("TLSv1.3")

    private fun readsBothAfterHandshake(protocol: String) =
        runBlocking {
            withTimeout(20.seconds) {
                val server: SSLEngine =
                    testServerTlsContext().createSSLEngine().apply {
                        useClientMode = false
                        enabledProtocols = arrayOf(protocol)
                    }
                val toServer = Channel<ByteArray>(Channel.UNLIMITED)
                val toClient = Channel<ByteArray>(Channel.UNLIMITED)
                var head: ByteBuffer? = null
                val client =
                    JvmTlsHandler(
                        config = TlsConfig.Insecure,
                        side = TlsSide.Client(Host("127.0.0.1"), Port(443)),
                        rawRead = { room, _ ->
                            // The room is asked for when bytes are given, as the socket does.
                            val buffer by lazy(LazyThreadSafetyMode.NONE) { room.room() }
                            val chunk = head?.takeIf { it.hasRemaining() } ?: ByteBuffer.wrap(toClient.receive()).also { head = it }
                            val into = buffer.byteBuffer
                            val n = minOf(into.remaining(), chunk.remaining())
                            into.put(into.position(), chunk, chunk.position(), n)
                            into.position(into.position() + n)
                            chunk.position(chunk.position() + n)
                            n
                        },
                        rawWrite = { buffer, _ ->
                            val from = buffer.byteBuffer
                            val bytes = ByteArray(from.remaining()).also { from.get(it) }
                            toServer.send(bytes)
                            bytes.size
                        },
                        clock = Clocks.System.monotonic,
                        answerWithin = Duration.INFINITE,
                    )
                coroutineScope {
                    launch { serve(server, toServer, toClient) }
                    client.handshake(10.seconds)
                }
                val read = ArrayList<String>()
                while (read.joinToString("").length < (FIRST + SECOND).length) {
                    val data =
                        try {
                            client.unwrap(10.seconds)
                        } catch (e: TransportException) {
                            if (e.failure !is TlsFault) throw e
                            read += "failed: ${e.message}"
                            break
                        }
                    read += data.readText(data.remaining())
                    client.giveBack(data)
                }
                assertEquals(FIRST + SECOND, read.joinToString(""), "reads after the $protocol handshake: $read")
            }
        }

    /**
     * Runs [server]'s side of the handshake, sending each flight as one chunk, and the flight that ends the handshake
     * together with [FIRST]; then [SECOND] on its own.
     */
    private suspend fun serve(
        server: SSLEngine,
        toServer: Channel<ByteArray>,
        toClient: Channel<ByteArray>,
    ) {
        server.beginHandshake()
        val flight = ByteArrayOutputStream()
        val fromClient = ByteBuffer.allocate(1 shl 17)
        val app = ByteBuffer.allocate(server.session.applicationBufferSize)
        while (true) {
            when (server.handshakeStatus!!) {
                SSLEngineResult.HandshakeStatus.NEED_TASK -> while (true) server.delegatedTask?.run() ?: break
                SSLEngineResult.HandshakeStatus.NEED_WRAP -> flight.write(seal(server, ByteBuffer.allocate(0)))
                SSLEngineResult.HandshakeStatus.NEED_UNWRAP,
                SSLEngineResult.HandshakeStatus.NEED_UNWRAP_AGAIN,
                -> {
                    if (flight.size() > 0) {
                        toClient.send(flight.toByteArray())
                        flight.reset()
                    }
                    while (true) {
                        fromClient.flip()
                        val result = server.unwrap(fromClient, app)
                        fromClient.compact()
                        if (result.status != SSLEngineResult.Status.BUFFER_UNDERFLOW) break
                        fromClient.put(toServer.receive())
                    }
                }
                SSLEngineResult.HandshakeStatus.NOT_HANDSHAKING,
                SSLEngineResult.HandshakeStatus.FINISHED,
                -> break
            }
        }
        flight.write(seal(server, ByteBuffer.wrap(FIRST.encodeToByteArray())))
        toClient.send(flight.toByteArray())
        toClient.send(seal(server, ByteBuffer.wrap(SECOND.encodeToByteArray())))
    }

    private fun seal(
        server: SSLEngine,
        plain: ByteBuffer,
    ): ByteArray {
        val out = ByteBuffer.allocate(server.session.packetBufferSize)
        server.wrap(plain, out)
        out.flip()
        return ByteArray(out.remaining()).also { out.get(it) }
    }

    private companion object {
        const val FIRST = "first-after-handshake;"
        const val SECOND = "second-after-handshake;"
    }
}
