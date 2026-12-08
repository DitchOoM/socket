package com.ditchoom.socket.quic.core.conn

import com.ditchoom.socket.quic.PathKey
import com.ditchoom.socket.quic.QuicError
import com.ditchoom.socket.quic.QuicheApi
import com.ditchoom.socket.quic.QuicheConn
import com.ditchoom.socket.quic.QuicheRecvInfo
import com.ditchoom.socket.quic.QuicheSendInfo
import com.ditchoom.socket.quic.StubQuicheApi
import com.ditchoom.socket.quic.core.life.ConnEnd
import com.ditchoom.socket.quic.core.loop.Via
import com.ditchoom.socket.quic.core.testing.ConnRig
import com.ditchoom.socket.quic.core.testing.FakeIo
import com.ditchoom.socket.quic.core.udp.ArrivedOn
import com.ditchoom.socket.quic.core.udp.DatagramBatchIo
import com.ditchoom.socket.quic.core.udp.ReceiveBatch
import com.ditchoom.socket.quic.core.udp.ReceiveBatchResult
import com.ditchoom.socket.quic.core.udp.ReceiveBuffer
import com.ditchoom.socket.quic.core.udp.SendBatch
import com.ditchoom.socket.quic.core.udp.SendBatchResult
import kotlin.reflect.KClass
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs

/**
 * quiche refuses a datagram: it holds the CONNECTION_CLOSE that says why, sends it at the next write, then drains. Over
 * a scripted quiche on virtual time: the close leaves, and the connection ends with quiche's error once it has, with no
 * further datagram and no timer.
 */
class QuicheRefusalConnTests {
    @Test
    fun aDatagramRefusedInTheHandshakeEndsItWithQuichesError() =
        refused(HandshakeFate.NotCompleted::class) { quiche ->
            quiche.stub.established =
                false
        }

    @Test
    fun aDatagramRefusedAsItCompletesTheHandshakeNeverReportsItComplete() =
        refused(HandshakeFate.NotCompleted::class) { quiche ->
            quiche.stub.established = false
            quiche.onRefusal = { quiche.stub.established = true }
        }

    @Test
    fun aDatagramRefusedAfterTheHandshakeEndsTheConnectionWithQuichesError() =
        refused(HandshakeFate.Completed::class) { quiche -> quiche.stub.established = true }

    private fun refused(
        fate: KClass<out HandshakeFate>,
        setup: (Refusing) -> Unit,
    ) {
        val quiche = Refusing(StubQuicheApi()).also(setup)
        val io = Arrivals()
        val rig = ConnRig(quiche, io = io)
        rig.pass(0)
        val sentBefore = io.sent
        val reportedBefore = rig.sink.established.size
        io.pending = 1
        rig.endpoint.readable(Via.Carrying)
        rig.pass(MS)
        rig.pass(2 * MS)
        assertEquals(1, io.sent - sentBefore, "the CONNECTION_CLOSE left")
        assertEquals(reportedBefore, rig.sink.established.size, "nothing is reported established by a refused datagram")
        val end = assertIs<ConnEnd.ByLocal>(rig.sink.ended.single(), "the end: ${rig.sink.ended}")
        assertEquals<QuicError>(quiche.error, end.error)
        assertEquals(fate, rig.sink.fates.single()::class)
    }

    /** quiche's recv that fails: it records its error, writes one datagram with its close, and drains. */
    private class Refusing(
        val stub: StubQuicheApi,
    ) : QuicheApi by stub {
        val error = QuicError.TransportParameterError("refused")
        var onRefusal = { }
        private var owed = 0
        private var draining = false

        override fun connRecv(
            conn: QuicheConn,
            buf: Long,
            bufLen: Int,
            recvInfo: QuicheRecvInfo,
        ): Int {
            stub.localError = error
            owed = 1
            onRefusal()
            return INVALID_TRANSPORT_PARAM
        }

        override fun connSend(
            conn: QuicheConn,
            buf: Long,
            bufLen: Int,
            sendInfo: QuicheSendInfo,
        ): Int {
            if (owed == 0) return 0
            owed = 0
            draining = true
            return CLOSE_BYTES
        }

        override fun connIsDraining(conn: QuicheConn) = draining
    }

    /** A socket that delivers [pending] datagrams from the rig's peer at its next read, and counts what is [sent]. */
    private class Arrivals(
        private val inner: FakeIo = FakeIo(),
    ) : DatagramBatchIo by inner {
        var pending = 0
        var sent = 0

        override fun send(batch: SendBatch): SendBatchResult {
            sent += batch.pending
            return inner.send(batch)
        }

        override fun receive(into: ReceiveBatch): ReceiveBatchResult {
            if (pending == 0) return ReceiveBatchResult.Nothing
            pending--
            into.received(into.take() as ReceiveBuffer, 100, PathKey(4, 443, 0L, 0x7F000001L), ArrivedOn.Unreported)
            return ReceiveBatchResult.Got
        }
    }

    private companion object {
        const val MS = 1_000_000L
        const val INVALID_TRANSPORT_PARAM = -8
        const val CLOSE_BYTES = 50
    }
}
