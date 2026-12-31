package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.pool.BufferPool
import com.ditchoom.outcome.getOrElse
import com.ditchoom.quic.IdleTimeout
import com.ditchoom.quic.IncomingStreams
import com.ditchoom.quic.PmtuDiscovery
import com.ditchoom.quic.QuicAbortCodes
import com.ditchoom.quic.QuicAppErrorCode
import com.ditchoom.quic.QuicClientOptions
import com.ditchoom.quic.QuicIncomingStream
import com.ditchoom.quic.QuicReceiveStream
import com.ditchoom.quic.QuicStream
import com.ditchoom.quic.ScopedRead
import com.ditchoom.quic.SendEnd
import com.ditchoom.quic.StreamWrite
import com.ditchoom.quic.acceptEachStream
import com.ditchoom.quic.getOrElse
import com.ditchoom.quic.readEach
import com.ditchoom.quic.trust.QuicCertificateCheck
import com.ditchoom.transport.tls.ApplicationProtocol
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

/**
 * A connection block's end resets the plain-form streams still open and then closes the connection gracefully; the
 * close waits for the acknowledgement of the finished stream's data, never for the reset. The network may hand the
 * peer the two datagrams in either order (UDP promises none), so what the peer's reader meets depends on that order,
 * and the library promises only what each order gives. Here the order is the link's: the client's datagrams are held
 * and released in the order the test names.
 */
class CloseOvertakesResetVirtualTests {
    private val options =
        QuicClientOptions.Default
            .withApplicationProtocols(listOf(ApplicationProtocol("test")))
            .withCertificateCheck(QuicCertificateCheck.Skipped)
            .withIdleTimeout((IdleTimeout.After.of(120.seconds) as IdleTimeout.After.Made.Ok).timeout)
            .withPmtuDiscovery(PmtuDiscovery.Off)
            .withIncomingStreams(IncomingStreams.Accept())
            .withAbortCodes(QuicAbortCodes.Default.withWriteCut(QuicAppErrorCode(CUT_CODE)))

    /** The reset reaches the server before the close: the open stream's reader meets the reset with the write-cut code. */
    @Test
    fun theResetReachingThePeerBeforeTheCloseEndsTheOpenStreamAsAPeerReset() =
        VirtualPair.with(options) { pair ->
            val met = blockEndsWithResetAndCloseHeld(pair) { it.release(End.Client) }
            val reset = assertIs<ScopedRead.End.PeerReset>(met.open, "the reset came first: ${met.open}")
            assertEquals(QuicAppErrorCode(CUT_CODE), reset.code, "the open plain stream is reset with the write-cut code")
            assertEquals(ScopedRead.End.PeerFinished, met.finished, "the finished stream ends as it was finished")
        }

    /**
     * The close reaches the server before the reset: the connection ended first, so the open stream's reader meets the
     * connection's end, and the reset that arrives at an ended connection changes nothing. The finished stream, whose
     * data the close waited for, still ends as it was finished.
     */
    @Test
    fun theCloseReachingThePeerBeforeTheResetEndsTheOpenStreamWithTheConnection() =
        VirtualPair.with(options) { pair ->
            val met = blockEndsWithResetAndCloseHeld(pair) { it.releaseReversed(End.Client) }
            assertIs<ScopedRead.End.ConnectionEnded>(met.open, "the close came first: ${met.open}")
            assertEquals(ScopedRead.End.PeerFinished, met.finished, "the finished stream ends as it was finished")
        }

    /** How the server's readers met the end of the client's two streams. */
    private class Met(
        val open: ScopedRead.NoData,
        val finished: ScopedRead.NoData,
    )

    /**
     * The client opens a stream and leaves it open, opens another and finishes it, and its server's acknowledgements are
     * held, so the block's end resets the open stream and the graceful close waits. Both the reset and, once the
     * acknowledgements are let go, the close are held at the link: [deliver] says in which order they reach the server.
     * Returns how the server's readers met the streams' ends.
     */
    private suspend fun CoroutineScope.blockEndsWithResetAndCloseHeld(
        pair: VirtualPair,
        deliver: (VirtualPair) -> Unit,
    ): Met {
        val server = pair.accept().public()
        val client = pair.client.connection.public()
        val ends = Channel<Pair<Long, ScopedRead.NoData>>(Channel.UNLIMITED)
        launch {
            server.acceptEachStream {
                val end = receiveOf(this).seam.readEach { }
                ends.trySend(id.id to end)
            }
        }
        // The server's acknowledgements wait at the link: the client's graceful close cannot finish before they are let go.
        pair.hold(End.Server)
        val opened = CompletableDeferred<Pair<Long, Long>>()
        val blockMayEnd = CompletableDeferred<Unit>()
        var closed = false
        launch {
            client.asBlock {
                val open = client.open().getOrElse { throw AssertionError("no stream: $it") }
                assertIs<StreamWrite.Written>(open.send.seam.writeAndFree(payload()))
                val finished = client.open().getOrElse { throw AssertionError("no stream: $it") }
                assertIs<StreamWrite.Written>(finished.send.seam.writeAndFree(payload(), SendEnd.Finish))
                opened.complete(open.id.id to finished.id.id)
                blockMayEnd.await()
            }
            closed = true
        }
        pair.runUntil { opened.isCompleted }
        val (openId, finishedId) = opened.await()
        val met = HashMap<Long, ScopedRead.NoData>()

        fun drain() {
            while (true) ends.tryReceive().getOrNull()?.let { met[it.first] = it.second } ?: return
        }
        // The finished stream's data and FIN reached the server, whose reader ended it, before the block ends.
        pair.runUntil {
            drain()
            finishedId in met
        }
        assertEquals(ScopedRead.End.PeerFinished, met[finishedId])
        pair.hold(End.Client)
        blockMayEnd.complete(Unit)
        // The reset is what the client sends first: it is out, and held, while the close still waits for the acknowledgement.
        pair.runUntil { pair.heldFrom(End.Client) > 0 }
        val resetOut = pair.heldFrom(End.Client)
        assertTrue(!closed, "the graceful close waits for the finished stream's acknowledgement, not for the reset")
        pair.release(End.Server)
        pair.runUntil { closed }
        assertTrue(pair.heldFrom(End.Client) > resetOut, "the close is out behind the reset: ${pair.heldFrom(End.Client)} datagrams held")
        deliver(pair)
        pair.runUntil {
            drain()
            openId in met
        }
        return Met(checkNotNull(met[openId]), checkNotNull(met[finishedId]))
    }

    private fun payload() =
        BufferPool.io.allocate(PAYLOAD.bytes).apply {
            repeat(PAYLOAD) { writeByte(it.toByte()) }
            resetForRead()
        }

    private fun receiveOf(incoming: QuicIncomingStream): QuicReceiveStream =
        when (incoming) {
            is QuicStream -> incoming.receive
            is QuicReceiveStream -> incoming
        }

    private companion object {
        const val PAYLOAD = 600
        const val CUT_CODE = 0x99L
    }
}
