package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.pool.BufferPool
import com.ditchoom.quic.IdleTimeout
import com.ditchoom.quic.IncomingStreams
import com.ditchoom.quic.PmtuDiscovery
import com.ditchoom.quic.QuicAppErrorCode
import com.ditchoom.quic.QuicClientOptions
import com.ditchoom.quic.QuicConnectionEnd
import com.ditchoom.quic.QuicError
import com.ditchoom.quic.QuicReceiveStream
import com.ditchoom.quic.QuicStream
import com.ditchoom.quic.QuicUnfinished
import com.ditchoom.quic.StreamWrite
import com.ditchoom.quic.acceptEachStream
import com.ditchoom.quic.getOrElse
import com.ditchoom.quic.readEach
import com.ditchoom.quic.trust.QuicCertificateCheck
import com.ditchoom.transport.ShutdownReport
import com.ditchoom.transport.tls.ApplicationProtocol
import kotlinx.coroutines.launch
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * What a client's close reports when the server application aborts after it read the client's whole write: it depends on
 * one thing only, whether the server's ACK for those bytes reached the client before the abort's CONNECTION_CLOSE did.
 * quiche sends no ACK inside an application close, so the order is the whole story; the pair fixes it.
 */
class PeerAbortReportVirtualTests {
    private val options =
        QuicClientOptions.Default
            .withApplicationProtocols(listOf(ApplicationProtocol("test")))
            .withCertificateCheck(QuicCertificateCheck.Skipped)
            .withIdleTimeout((IdleTimeout.After.of(30.seconds) as IdleTimeout.After.Made.Ok).timeout)
            .withPmtuDiscovery(PmtuDiscovery.Off)
            .withIncomingStreams(IncomingStreams.Accept())

    /** The ACKs the server sent for the whole payload are lost before the abort: the close reports what no ACK covers. */
    @Test
    fun anAbortThatOvertakesTheServersAcksLeavesTheClientsWriteUnacknowledged() =
        VirtualPair.with(options) { pair ->
            val end = serverAbortsAfterTheWholePayload(pair, acksReachTheClientFirst = false)
            val report = assertIs<ShutdownReport.Incomplete>(end)
            val stream = assertIs<QuicUnfinished>(report.unfinished.single()).streams.single()
            assertEquals(0L, stream.notSent.inWholeBytes, "every byte left in a packet")
            assertEquals(PAYLOAD.toLong(), stream.sentNoAck.inWholeBytes + stream.acked.inWholeBytes, "the split covers what was written")
            assertTrue(stream.sentNoAck.inWholeBytes > 0L, "the tail has no ACK")
        }

    /** The ACKs for the whole payload reach the client before the abort does: nothing is owed, the close is clean. */
    @Test
    fun anAbortAfterTheServersAcksReachedTheClientLeavesNothingUnacknowledged() =
        VirtualPair.with(options) { pair ->
            assertEquals(ShutdownReport.Clean, serverAbortsAfterTheWholePayload(pair, acksReachTheClientFirst = true))
        }

    /**
     * The client writes [PAYLOAD] bytes with the server's datagrams held; the server's handler reads them all; the server's
     * ACKs are either delivered to the client or lost, and only then the server aborts and its CONNECTION_CLOSE is let out.
     * Returns the client's close report.
     */
    private suspend fun kotlinx.coroutines.CoroutineScope.serverAbortsAfterTheWholePayload(
        pair: VirtualPair,
        acksReachTheClientFirst: Boolean,
    ): ShutdownReport {
        val server = pair.accept().public()
        val client = pair.client.connection.public()
        var seen = 0
        launch {
            server.acceptEachStream {
                val receive = if (this is QuicStream) this.receive else this as QuicReceiveStream
                receive.seam.readEach { seen += it.remaining() }
            }
        }
        pair.hold(End.Server)
        var written = false
        launch {
            val stream = client.open().getOrElse { throw AssertionError("no stream: $it") }
            assertIs<StreamWrite.Written>(stream.send.seam.writeAndFree(payload()))
            written = true
        }
        pair.runUntil { written && seen == PAYLOAD }
        // Past the peer's ack delay, before a probe timeout: the server acknowledged everything and the client has not retried.
        pair.runFor(50.milliseconds)
        assertTrue(pair.heldFrom(End.Server) > 0, "the server acknowledged what it read")
        if (acksReachTheClientFirst) pair.deliverHeldNow(End.Server) else pair.link.takeHeld(End.Server)
        pair.hold(End.Server)
        launch { server.abort(QuicError.ApplicationError(CLOSE_CODE)) }
        pair.runUntil { pair.heldFrom(End.Server) > 0 }
        pair.release(End.Server)
        var report: ShutdownReport? = null
        launch {
            assertEquals(
                QuicAppErrorCode(CLOSE_CODE),
                assertIs<QuicConnectionEnd.Closed.ByPeer.App>(client.awaitQuicEnd()).code,
            )
            report = client.close()
        }
        pair.runUntil { report != null }
        return report!!
    }

    private fun payload() =
        BufferPool.io.allocate(PAYLOAD.bytes).apply {
            repeat(PAYLOAD) { writeByte(it.toByte()) }
            resetForRead()
        }

    private companion object {
        const val PAYLOAD = 5_000
        const val CLOSE_CODE = 0x77L
    }
}
