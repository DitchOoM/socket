package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.freeIfNeeded
import com.ditchoom.buffer.pool.BufferPool
import com.ditchoom.buffer.writeText
import com.ditchoom.io.Clocks
import com.ditchoom.io.testkit.bufferOrNull
import com.ditchoom.quic.QuicCloseException
import com.ditchoom.quic.QuicConnectionEnd
import com.ditchoom.quic.QuicError
import com.ditchoom.quic.ServerEarlyData
import com.ditchoom.quic.Tracing
import com.ditchoom.quic.quiche.core.demux.ResetKey
import com.ditchoom.quic.quiche.core.demux.ResetTokens
import com.ditchoom.quic.quiche.core.demux.ServerConfig
import com.ditchoom.quic.quiche.core.demux.withCoreEchoServer
import com.ditchoom.quic.quiche.core.inject.QuicPacketOpener
import com.ditchoom.quic.quiche.core.testing.RealClock
import com.ditchoom.quic.quiche.core.testing.RealTime
import com.ditchoom.quic.quiche.core.testing.nativeBytes
import com.ditchoom.quic.quiche.hexToBytes
import com.ditchoom.quic.session.QuicResumption
import com.ditchoom.quic.session.QuicSessionMemory
import com.ditchoom.quic.session.QuicSessionStore
import com.ditchoom.quic.session.QuicSessionTicket
import com.ditchoom.quic.session.QuicSessionTicketState
import com.ditchoom.quic.trace.QlogDeclaration
import com.ditchoom.quic.trace.QuicConnectionCapture
import com.ditchoom.quic.trace.QuicTraceCapture
import com.ditchoom.quic.trace.RecordingWrites
import com.ditchoom.sansio.SystemEntropy
import com.ditchoom.testkit.flight.recordedBlocking
import com.ditchoom.testsuite.quic.skipOnMissingNativeLib
import com.ditchoom.trace.TraceEvent
import com.ditchoom.trace.TraceSink
import kotlinx.coroutines.flow.filterIsInstance
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.job
import kotlinx.coroutines.withTimeout
import java.net.InetSocketAddress
import java.nio.ByteBuffer
import java.nio.channels.DatagramChannel
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.fail
import kotlin.time.Duration.Companion.seconds

private val realClock = RealClock(RealTime.LoopbackSocket)

/**
 * A resumed connection is not reset with the token of the connection its ticket came from. RFC 9000 §7.4.1: a client
 * MUST NOT use a remembered `stateless_reset_token`; the token is the server's for that connection's first id, and a
 * reset for that id (its late packets drawing one, say) is not a reset of the new connection. quiche restores every
 * parameter a ticket remembers, the token among them, and compares each undecryptable datagram with it until the new
 * handshake replaces it.
 *
 * Forced order: the first connection ends after its ticket arrived; then, from the server's address, the second one's
 * Initial is answered only with a reset carrying the first connection's token, as a server under the same reset key
 * derives it. A client that took the token ends at once with no error recorded; one that did not waits out its handshake.
 */
class CoreResumedResetTokenTests {
    private class Recording : TraceSink {
        private val recorded = ConcurrentLinkedQueue<TraceEvent>()

        val events: List<TraceEvent> get() = recorded.toList()

        override fun emit(event: TraceEvent) {
            recorded.add(event)
        }
    }

    @Test
    fun aResetForTheTicketsConnectionDoesNotEndTheResumedOne() = resumedAfterAResetForTheTicketsConnection(zeroRtt = false)

    /**
     * The same with 0-RTT offered: the ticket then keeps the parameters it remembers (they serve the early data), so the
     * token is quiche's to forget, which its patch does.
     */
    @Test
    fun aResetForTheTicketsConnectionDoesNotEndTheConnectionResumedWithZeroRtt() = resumedAfterAResetForTheTicketsConnection(zeroRtt = true)

    private fun resumedAfterAResetForTheTicketsConnection(zeroRtt: Boolean) =
        recordedBlocking {
            skipOnMissingNativeLib(CoreResumedResetTokenTests::class) {
                val key = ResetKey.Shared.drawn()
                val sink = Recording()
                val store = QuicSessionStore.InMemory(QuicSessionMemory(Clocks.System))
                val first =
                    coreTestOptions
                        .withSessionStore(store)
                        .withEarlyData(if (zeroRtt) ServerEarlyData.Accepted else ServerEarlyData.Refused)
                        .withTrace(
                            Tracing.Captured(
                                QuicTraceCapture
                                    .minting(
                                        { QuicConnectionCapture(sink) },
                                        QlogDeclaration.NotBudgeted,
                                    ).withWrites(RecordingWrites.Through),
                            ),
                        )
                var port = 0
                var ticket: QuicSessionTicket? = null
                val served = coreTestOptions.withEarlyData(if (zeroRtt) ServerEarlyData.Accepted else ServerEarlyData.Refused)
                withCoreEchoServer(
                    realClock,
                    config = ServerConfig(statelessReset = key, clocks = realClock.clocks),
                    options = served,
                ) { server ->
                    port = server.port
                    val client = connectCore(realClock, server.port, options = first, loops = realClock.loops)
                    client.connection.echoOnce()
                    ticket =
                        withTimeout(WAIT) {
                            client.connection.sessionTicket
                                .filterIsInstance<QuicSessionTicketState.Issued>()
                                .first()
                                .ticket
                        }
                    client.connection.close(QuicError.NoError)
                    val job = client.connection.coroutineContext.job
                    withTimeout(WAIT) { job.join() }
                }
                // The server's first id for the first connection: the source id of its first long header.
                val serverInitial =
                    sink.events
                        .filterIsInstance<TraceEvent.DgramIn>()
                        .first()
                        .payloadHex
                        .hexToBytes()
                val firstId = (QuicPacketOpener.locate(serverInitial, 0).first() as QuicPacketOpener.Located.Long).scid
                val token = tokenOf(key, firstId)

                val offeredTicket = AtomicReference<Boolean>()
                DatagramChannel.open().bind(InetSocketAddress("127.0.0.1", port)).use { address ->
                    val answering =
                        thread(isDaemon = true, name = "reset-for-the-ticket") {
                            val buf = ByteBuffer.allocate(MAX_DATAGRAM)
                            val from = address.receive(buf)
                            val initial = ByteArray(buf.flip().remaining()).also { buf.get(it) }
                            offeredTicket.set(offersAPreSharedKey(initial))
                            val reset = Random.nextBytes(RESET_LENGTH - token.size) + token
                            reset[0] = ((reset[0].toInt() and UNPREDICTABLE_FIRST) or SHORT_FIXED).toByte()
                            address.send(ByteBuffer.wrap(reset), from)
                        }
                    // 0-RTT is offered by naming the ticket; a store alone resumes without it.
                    val second =
                        if (zeroRtt) {
                            coreTestOptions
                                .withEarlyData(ServerEarlyData.Accepted)
                                .withSessionStore(QuicSessionStore.NotKept)
                                .withResumption(QuicResumption.ResumeWithEarlyData(checkNotNull(ticket)) {})
                        } else {
                            coreTestOptions.withSessionStore(store)
                        }
                    val failure =
                        runCatching {
                            connectCore(realClock, port, options = second, timeout = HANDSHAKE_BOUND, loops = realClock.loops)
                        }.exceptionOrNull()
                    answering.join(WAIT.inWholeMilliseconds)
                    assertEquals(true, offeredTicket.get(), "the second connection resumed with the first one's ticket")
                    val end = assertIs<QuicCloseException>(failure, "nothing answered the handshake").end
                    assertIs<QuicConnectionEnd.TimedOut.Handshake>(end, "the old connection's token ended the resumed one")
                }
            }
        }

    private suspend fun CoreConnection.echoOnce() {
        val stream = openStream()
        val out = BufferPool.io.allocate(PAYLOAD.length.bytes)
        out.writeText(PAYLOAD)
        out.resetForRead()
        stream.writeAvailableAndFree(out, WAIT)
        val back = stream.read(WAIT)
        val backBytes = back.bufferOrNull() ?: fail("no echo: $back")
        backBytes.freeIfNeeded()
    }

    /** The token a server holding [key] derives for the 16-byte [id]. */
    private fun tokenOf(
        key: ResetKey,
        id: ByteArray,
    ): ByteArray {
        check(id.size == 2 * Long.SIZE_BYTES) { "a 16-byte id: ${id.size}" }

        fun half(from: Int) = (from until from + Long.SIZE_BYTES).fold(0L) { acc, i -> (acc shl 8) or (id[i].toLong() and 0xff) }
        val tokens = ResetTokens(key, SystemEntropy.shared)
        val out = nativeBytes(ResetTokens.TOKEN_BYTES)
        try {
            tokens.write(half(0), half(Long.SIZE_BYTES), out, 0)
            return ByteArray(ResetTokens.TOKEN_BYTES) { out.byteAt(it).toByte() }
        } finally {
            out.free()
            tokens.free()
        }
    }

    /** Whether the ClientHello in the client's first Initial carries `pre_shared_key` (RFC 8446 §4.2.11): it resumes. */
    private fun offersAPreSharedKey(datagram: ByteArray): Boolean {
        val initial = QuicPacketOpener.locate(datagram, 0).first() as QuicPacketOpener.Located.Long
        val keys = QuicPacketOpener.initialKeys(initial.dcid).first
        val hello = QuicPacketOpener.cryptoData(QuicPacketOpener.open(datagram, initial, keys, -1).payload)
        var p = 4 + 2 + 32
        p += 1 + (hello[p].toInt() and 0xff) // legacy_session_id
        p += 2 + u16(hello, p) // cipher_suites
        p += 1 + (hello[p].toInt() and 0xff) // legacy_compression_methods
        val end = p + 2 + u16(hello, p)
        p += 2
        while (p < end) {
            if (u16(hello, p) == PRE_SHARED_KEY) return true
            p += 4 + u16(hello, p + 2)
        }
        return false
    }

    private fun u16(
        bytes: ByteArray,
        at: Int,
    ): Int = ((bytes[at].toInt() and 0xff) shl 8) or (bytes[at + 1].toInt() and 0xff)

    private companion object {
        const val PAYLOAD = "a ticket"
        val WAIT = 10.seconds
        val HANDSHAKE_BOUND = 2.seconds
        const val MAX_DATAGRAM = 2_048
        const val RESET_LENGTH = 40
        const val PRE_SHARED_KEY = 0x29
        const val SHORT_FIXED = 0x40
        const val UNPREDICTABLE_FIRST = 0x3F
    }
}
