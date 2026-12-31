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
import com.ditchoom.quic.QuicError
import com.ditchoom.quic.QuicIncomingStream
import com.ditchoom.quic.QuicReceiveStream
import com.ditchoom.quic.QuicStream
import com.ditchoom.quic.ScopedRead
import com.ditchoom.quic.StreamWrite
import com.ditchoom.quic.acceptEachStream
import com.ditchoom.quic.getOrElse
import com.ditchoom.quic.quiche.core.life.ConnEnd
import com.ditchoom.quic.readEach
import com.ditchoom.quic.trust.QuicCertificateCheck
import com.ditchoom.transport.tls.ApplicationProtocol
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

/**
 * A connection block whose scope is cancelled while a stream is open: the work will never finish, so the stream is cut
 * with the write-cut code, and the connection still closes gracefully with NO_ERROR, within the close linger. The
 * handler did not fail, so the peer never reads the handler-failed application error. A block that throws does.
 */
class CancelledBlockClosesGracefullyVirtualTests {
    private val options =
        QuicClientOptions.Default
            .withApplicationProtocols(listOf(ApplicationProtocol("test")))
            .withCertificateCheck(QuicCertificateCheck.Skipped)
            .withIdleTimeout((IdleTimeout.After.of(120.seconds) as IdleTimeout.After.Made.Ok).timeout)
            .withPmtuDiscovery(PmtuDiscovery.Off)
            .withIncomingStreams(IncomingStreams.Accept())
            .withAbortCodes(
                QuicAbortCodes.Default
                    .withWriteCut(QuicAppErrorCode(CUT_CODE))
                    .withHandlerFailed(QuicAppErrorCode(FAILED_CODE)),
            )

    @Test
    fun aCancelledBlockCutsItsOpenStreamAndClosesTheConnectionWithNoErrorWithinTheLinger() =
        VirtualPair.with(options) { pair ->
            val met = Channel<ScopedRead.NoData>(Channel.UNLIMITED)
            val serverSide = pair.accept()
            val server = serverSide.public()
            val client = pair.client.connection.public()
            launch { server.acceptEachStream { met.trySend(receiveOf(this).seam.readEach { }) } }
            val opened = CompletableDeferred<Unit>()
            val block =
                launch {
                    client.asBlock {
                        val open = client.open().getOrElse { throw AssertionError("no stream: $it") }
                        assertIs<StreamWrite.Written>(open.send.seam.writeAndFree(payload()))
                        opened.complete(Unit)
                        awaitCancellation()
                    }
                }
            pair.runUntil { opened.isCompleted }
            val cancelledAt = pair.now()
            block.cancel()
            pair.runUntil { serverSide.end() is EdgeEnd.Ended }
            val end = assertIs<EdgeEnd.Ended>(serverSide.end()).end
            val closed = assertIs<ConnEnd.ByPeerTransport>(end, "the peer reads a plain close, not a failed handler: $end")
            assertEquals(QuicError.NoError, closed.error)
            val elapsedMs = (pair.now() - cancelledAt) / 1_000_000
            assertTrue(pair.now() - cancelledAt < LINGER_NANOS, "the close came within the linger: $elapsedMs ms")
            val stream = met.receive()
            val reset = assertIs<ScopedRead.End.PeerReset>(stream, "the open stream was cut, not finished: $stream")
            assertEquals(QuicAppErrorCode(CUT_CODE), reset.code)
            pair.runUntil { block.isCompleted }
        }

    @Test
    fun aBlockThatThrowsStillClosesWithTheHandlerFailedCode() =
        VirtualPair.with(options) { pair ->
            val serverSide = pair.accept()
            val client = pair.client.connection.public()
            val block = launch { runCatching { client.asBlock { error("handler bug") } }.exceptionOrNull() }
            pair.runUntil { serverSide.end() is EdgeEnd.Ended }
            val end = assertIs<EdgeEnd.Ended>(serverSide.end()).end
            val closed = assertIs<ConnEnd.ByPeerApplication>(end, "a throw is a failure: $end")
            assertEquals(QuicAppErrorCode(FAILED_CODE), closed.code)
            pair.runUntil { block.isCompleted }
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
        const val FAILED_CODE = 0x77L
        val LINGER_NANOS = 10.seconds.inWholeNanoseconds
    }
}
