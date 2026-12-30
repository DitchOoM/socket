package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.deterministic
import com.ditchoom.buffer.freeIfNeeded
import com.ditchoom.io.datagram.DatagramRefusal
import com.ditchoom.io.testkit.bufferOrNull
import com.ditchoom.quic.IdleTimeout
import com.ditchoom.quic.PmtuDiscovery
import com.ditchoom.quic.QuicClientOptions
import com.ditchoom.quic.QuicCloseException
import com.ditchoom.quic.QuicError
import com.ditchoom.quic.quiche.core.life.CloseChoice
import com.ditchoom.quic.quiche.core.life.CloseOutcome
import com.ditchoom.quic.quiche.core.life.DrainUntil
import com.ditchoom.quic.quiche.core.time.RttPrior
import com.ditchoom.quic.trust.QuicCertificateCheck
import com.ditchoom.transport.tls.ApplicationProtocol
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertSame
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * A client whose carrying socket failed closes: a graceful close is flushed on the socket that works, however far its validation or its
 * open had come, and with no socket at all a close returns and lets go of the loop.
 */
class CoreLostSocketCloseVirtualTests {
    private val options =
        QuicClientOptions.Default
            .withApplicationProtocols(listOf(ApplicationProtocol("test")))
            .withCertificateCheck(QuicCertificateCheck.Skipped)
            .withIdleTimeout((IdleTimeout.After.of(30.seconds) as IdleTimeout.After.Made.Ok).timeout)
            .withPmtuDiscovery(PmtuDiscovery.Off)

    @Test
    fun aGracefulCloseWhileTheReplacementValidatesIsFlushedOnIt() =
        flushedOnTheNewSocket { pair ->
            pair.carryingDies(DatagramRefusal.LinkRefusal.Closed)
            pair.runUntil(within = 1.seconds) { pair.clientSockets == 2 }
        }

    /** The socket opens a moment after the close was asked: it was asked for before, and carries the flush. */
    @Test
    fun aGracefulCloseWhileTheReplacementOpensIsFlushedOnIt() =
        flushedOnTheNewSocket { pair ->
            pair.opensTake = 300.milliseconds
            pair.carryingDies(DatagramRefusal.LinkRefusal.Closed)
            pair.runFor(100.milliseconds)
            assertEquals(1, pair.opensAsked, "precondition")
        }

    /** The carrying socket dies after the close was asked, while another one was being probed. */
    @Test
    fun aSocketThatDiesDuringTheFlushLeavesItToTheOneBeingProbed() =
        flushedOnTheNewSocket(afterClose = { it.carryingDies(DatagramRefusal.LinkRefusal.Closed) }) { pair ->
            pair.hold(End.Server)
            pair.client.parts.migrate(ANY_V4, RttPrior.CONFIGURED, pair.freshNetwork())
            pair.runUntil(within = 1.seconds) { pair.clientSockets == 2 }
        }

    /** The other socket's path had failed once and waited for its next try, which a closing connection never makes. */
    @Test
    fun aSocketThatDiesDuringTheFlushLeavesItToTheOneWaitingForItsNextTry() =
        flushedOnTheNewSocket(afterClose = { it.carryingDies(DatagramRefusal.LinkRefusal.Closed) }) { pair ->
            pair.strandAMove(this)
            pair.hold(End.Server)
        }

    private fun flushedOnTheNewSocket(
        afterClose: (VirtualPair) -> Unit = {},
        lose: suspend CoroutineScope.(VirtualPair) -> Unit,
    ) = VirtualPair.with(options) { pair ->
        val serverSide = pair.accept()
        var received = 0L
        launch {
            val stream = serverSide.acceptStream()
            // The stream has no end of its own: the client's close ends it, by an exception.
            assertFailsWith<QuicCloseException> {
                while (true) {
                    val read = stream.read(20.seconds).bufferOrNull() ?: return@launch
                    received += read.remaining()
                    read.freeIfNeeded()
                }
            }
        }
        val stream = pair.client.connection.openStream()
        lose(pair)
        launch { repeat(CHUNKS) { stream.writeAvailableAndFree(payload(), 1.seconds) } }
        pair.runFor(1.milliseconds)
        var outcome: CloseOutcome = CloseOutcome.NotAsked
        launch { outcome = pair.client.connection.close(CloseChoice.Graceful(LIMIT.inWholeNanoseconds, DrainUntil.Acknowledged)) }
        pair.runFor(1.milliseconds)
        afterClose(pair)
        pair.runFor(1.milliseconds)
        pair.release(End.Server)
        pair.runUntil(within = LIMIT * 2) { outcome !== CloseOutcome.NotAsked }
        assertSame(CloseOutcome.Drained, outcome, "the flush did not go out on the socket that works")
        pair.runFor(200.milliseconds)
        assertEquals<Number>(CHUNKS * CHUNK.toLong(), received, "the peer did not receive all of it")
        assertIs<EdgeEnd.Ended>(serverSide.end(), "the peer was not told of the close")
    }

    /** A close with no path at all: it returns by its limit, and the loop lets go of the connection. */
    @Test
    fun aGracefulCloseWithNoPathReturns() =
        offline { pair ->
            var closed = false
            launch {
                pair.client.connection.close(CloseChoice.Graceful(LIMIT.inWholeNanoseconds, DrainUntil.Acknowledged))
                closed = true
            }
            pair.runUntil(within = LIMIT + 1.seconds) { closed }
        }

    @Test
    fun anImmediateCloseWithNoPathReturns() = offline { pair -> pair.client.connection.closeNow(QuicError.NoError) }

    /** What a cancelled owner does. */
    @Test
    fun anAbandonedConnectionWithNoPathLetsGo() = offline { pair -> pair.client.connection.abandon(QuicError.NoError) }

    private fun offline(close: suspend CoroutineScope.(VirtualPair) -> Unit) =
        VirtualPair.with(options) { pair ->
            pair.refuseOpens = true
            pair.carryingDies(DatagramRefusal.LinkRefusal.Closed)
            pair.runFor(1.seconds)
            close(pair)
            pair.runUntil(within = 2.seconds) { pair.client.connection.end() is EdgeEnd.Ended }
            val asked = pair.opensAsked
            pair.runUntil(within = LINGERS) { pair.clientSockets == 0 }
            pair.runFor(1.seconds)
            assertEquals(asked, pair.opensAsked, "a closed connection asks for no socket")
        }

    private fun payload(): PlatformBuffer =
        BufferFactory.deterministic().allocate(CHUNK.bytes).apply {
            repeat(CHUNK) { writeByte(it.toByte()) }
            resetForRead()
        }

    private companion object {
        const val CHUNK = 1000
        const val CHUNKS = 4
        val LIMIT: Duration = 5.seconds

        /** How long an ended connection keeps its ids at most: three probe timeouts of the pair's path, and the backoff it had. */
        val LINGERS: Duration = 20.seconds
    }
}
