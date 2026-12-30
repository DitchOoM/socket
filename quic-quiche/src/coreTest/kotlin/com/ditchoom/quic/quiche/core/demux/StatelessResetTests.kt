@file:OptIn(ExperimentalAtomicApi::class)

package com.ditchoom.quic.quiche.core.demux

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.deterministic
import com.ditchoom.buffer.writeBytes
import com.ditchoom.io.Deadline
import com.ditchoom.io.datagram.PeerKey
import com.ditchoom.io.datagram.ReceiveResult
import com.ditchoom.io.writeFully
import com.ditchoom.leakkit.leakedMemory
import com.ditchoom.quic.QuicConnectionEnd
import com.ditchoom.quic.describe
import com.ditchoom.quic.forServer
import com.ditchoom.quic.quiche.MoveOutcome
import com.ditchoom.quic.quiche.core.conn.MismatchResponse
import com.ditchoom.quic.quiche.core.edge.ConnectionPhase
import com.ditchoom.quic.quiche.core.edge.CoreServer
import com.ditchoom.quic.quiche.core.edge.connectCore
import com.ditchoom.quic.quiche.core.edge.coreServe
import com.ditchoom.quic.quiche.core.edge.coreTestOptions
import com.ditchoom.quic.quiche.core.edge.openStream
import com.ditchoom.quic.quiche.core.testing.RealClock
import com.ditchoom.quic.quiche.core.testing.RealTime
import com.ditchoom.quic.quiche.core.testing.platformQuicheApi
import com.ditchoom.quic.quiche.core.testing.platformTlsConfig
import com.ditchoom.quic.quiche.core.testing.testNetStack
import com.ditchoom.quic.quiche.core.udp.BatchSent
import com.ditchoom.quic.quiche.core.udp.EndpointLinks
import com.ditchoom.quic.quiche.core.udp.ReceiveBatch
import com.ditchoom.quic.quiche.core.udp.SendBatch
import com.ditchoom.quic.quiche.core.udp.SocketTicket
import com.ditchoom.quic.quiche.describe
import com.ditchoom.quic.quiche.moveOnce
import com.ditchoom.quic.quiche.wildcardOf
import com.ditchoom.testkit.flight.recordedBlocking
import kotlinx.coroutines.flow.filterIsInstance
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeout
import kotlin.concurrent.atomics.AtomicInt
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

private val realClock = RealClock(RealTime.LoopbackSocket)

/**
 * A server that no longer holds a connection answers its client's next packet with a stateless reset (RFC 9000 §10.3),
 * and the client, which the server's first connection told the token, ends at once and without an error recorded.
 */
class StatelessResetTests {
    @Test
    fun aServerThatTookOverTheAddressResetsTheClientOfTheOneBeforeAndItEndsWithNoErrorRecorded() =
        recordedBlocking {
            val key = ResetKey.Shared.drawn()
            val muted = AtomicReference(Muting.Speaking)
            val first = serve(ServerConfig(statelessReset = key, clocks = realClock.clocks), loopbackV4()) { MutedIo(it, muted) }
            val client = connectCore(realClock, first.port, loops = realClock.loops)
            // The first server goes without a word: its close never reaches the client, which still holds the connection.
            muted.store(Muting.Muted)
            first.close()
            val seen = SeenIo.Facts()
            val second = serve(ServerConfig(statelessReset = key, clocks = realClock.clocks), loopbackV4(first.port)) { SeenIo(it, seen) }
            try {
                val stream = client.connection.openStream()
                val payload =
                    BufferFactory.deterministic().allocate(PAYLOAD.bytes).apply {
                        writeBytes(ByteArray(PAYLOAD))
                        resetForRead()
                    }
                stream.writeFully(payload, WAIT)
                val closed =
                    withTimeout(WAIT) {
                        client.connection.state
                            .filterIsInstance<ConnectionPhase.Closed>()
                            .first()
                    }
                val end = closed.end
                assertEquals<QuicConnectionEnd>(QuicConnectionEnd.Network.Unexplained, end, "the reset ended the client")
                val sent = seen.sent.load()
                assertTrue(sent.isNotEmpty(), "the second server sent the reset")
                for (reset in sent) {
                    assertEquals(SHORT_FORM, reset.first and FORM_BITS, "a reset looks like a short header: $sent")
                    assertTrue(reset.length >= MIN_RESET, "a reset carries unpredictable bits before its token: $sent")
                    assertTrue(reset.length < seen.largestReceived.load(), "a reset is shorter than what it answers: $sent")
                }
            } finally {
                second.close()
            }
        }

    /**
     * After a move the client sends on an id the server issued in a NEW_CONNECTION_ID frame, whose reset token came in
     * that frame rather than in the transport parameters; a reset bearing it ends the client all the same (RFC 9000
     * §10.3.1). nginx reset our client this way after its moves in the interop runner (run 47392586949), and the client
     * waited out its idle timeout.
     */
    @Test
    fun aClientResetOnAnIdItMovedOntoEndsAtOnceAndWithNoErrorRecorded() =
        recordedBlocking {
            val key = ResetKey.Shared.drawn()
            val muted = AtomicReference(Muting.Speaking)
            val first = serve(ServerConfig(statelessReset = key, clocks = realClock.clocks), loopbackV4()) { MutedIo(it, muted) }
            val client = connectCore(realClock, first.port, loops = realClock.loops)
            val moved = moveOnce(client, wildcardOf(client), WAIT)
            assertIs<MoveOutcome.Moved>(moved, "the client moved onto another id: ${moved.describe()}")
            muted.store(Muting.Muted)
            first.close()
            val second = serve(ServerConfig(statelessReset = key, clocks = realClock.clocks), loopbackV4(first.port)) { it }
            try {
                val stream = client.connection.openStream()
                val payload =
                    BufferFactory.deterministic().allocate(PAYLOAD.bytes).apply {
                        writeBytes(ByteArray(PAYLOAD))
                        resetForRead()
                    }
                stream.writeFully(payload, WAIT)
                // Well inside the idle timeout, which is what ends a client that does not read the reset as one.
                val closed =
                    withTimeout(WAIT) {
                        client.connection.state
                            .filterIsInstance<ConnectionPhase.Closed>()
                            .first()
                    }
                assertEquals<QuicConnectionEnd>(QuicConnectionEnd.Network.Unexplained, closed.end, "the reset ended the client")
            } finally {
                second.close()
            }
        }

    private suspend fun serve(
        config: ServerConfig,
        bind: PeerKey,
        wrapIo: (EndpointLinks) -> EndpointLinks,
    ): CoreServer =
        coreServe(
            mismatch = MismatchResponse.Fail,
            bind = bind,
            tls = platformTlsConfig(),
            options = coreTestOptions.forServer(),
            factory = leakedMemory(),
            api = platformQuicheApi(),
            readPolicy = Deadline.Within(WAIT),
            writePolicy = Deadline.Within(WAIT),
            config = config,
            wrapIo = wrapIo,
            stack = testNetStack,
            clock = realClock,
        )

    /** Records the first byte and length of every datagram sent, and the length of the largest received. */
    private class SeenIo(
        private val real: EndpointLinks,
        private val facts: Facts,
    ) : EndpointLinks by real {
        class Sent(
            val first: Int,
            val length: Int,
        ) {
            override fun toString(): String = "0x${first.toString(16)}/$length"
        }

        class Facts {
            val sent = AtomicReference<List<Sent>>(emptyList())
            val largestReceived = AtomicInt(0)
        }

        override fun send(batch: SendBatch): BatchSent {
            val now = ArrayList<Sent>(batch.pending)
            for (n in 0 until batch.pending) now += Sent(batch.storage.byteAt(batch.offsetOf(n)), batch.lengthOf(n))
            facts.sent.store(facts.sent.load() + now)
            return real.send(batch)
        }

        override fun receive(
            ticket: SocketTicket,
            into: ReceiveBatch,
        ): ReceiveResult {
            val result = real.receive(ticket, into)
            for (i in 0 until into.count) facts.largestReceived.store(maxOf(facts.largestReceived.load(), into.lengthAt(i)))
            return result
        }
    }

    private companion object {
        val WAIT = 5.seconds
        const val PAYLOAD = 64
        const val FORM_BITS = 0xC0
        const val SHORT_FORM = 0x40
        const val MIN_RESET = 21
    }
}
