package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.ByteCount
import com.ditchoom.buffer.ByteOrder
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.deterministic
import com.ditchoom.quic.QuicStreamId
import com.ditchoom.quic.quiche.QuicRole
import com.ditchoom.quic.quiche.QuicheApi
import com.ditchoom.quic.quiche.QuicheConn
import com.ditchoom.quic.quiche.StreamRecvStep
import com.ditchoom.quic.quiche.StubQuicheApi
import com.ditchoom.quic.quiche.core.life.QuicheConnRef
import com.ditchoom.quic.quiche.core.observe.testDriverActions
import com.ditchoom.quic.quiche.core.stream.EarlyCopy
import com.ditchoom.quic.quiche.core.stream.SendBook
import com.ditchoom.quic.quiche.core.stream.StreamIo
import com.ditchoom.quic.quiche.core.stream.StreamTable
import com.ditchoom.quic.quiche.core.testing.testLoopMemory
import kotlin.test.Test
import kotlin.test.assertEquals

/** A pool hands back a larger buffer than asked for whenever one is idle: a read asks quiche for the read's size, never for the buffer's. */
class ReadSizeTests {
    @Test
    fun aLargerBufferFromThePoolDoesNotSetHowMuchAReadAsksFor() {
        val asked = ArrayList<Int>()
        val stub = StubQuicheApi()
        stub.streamRecvSteps.addLast(StreamRecvStep.data(100, false))
        val api =
            object : QuicheApi by stub {
                override fun connStreamRecvStep(
                    conn: QuicheConn,
                    streamId: QuicStreamId,
                    buf: Long,
                    bufLen: Int,
                ): StreamRecvStep = stub.connStreamRecvStep(conn, streamId, buf, bufLen).also { asked += bufLen }
            }
        val q = QuicheConnRef(api, QuicheConn(1L))
        val table = StreamTable(q, StreamIo(q, testDriverActions()), QuicRole.Client, testLoopMemory().drains, EarlyCopy.Off, SendBook())
        val idle = IdleRead()
        val bytes = LentBytes(idle, Oversized(BufferFactory.deterministic()))
        table.fill(QuicStreamId(0L), bytes, {}, {})
        assertEquals(listOf(LentBytes.ROOM), asked)
        assertEquals(LentBytes.ROOM, bytes.room)
        bytes.giveBack()
        idle.close()
    }

    /** Every buffer is four times what was asked for. */
    private class Oversized(
        private val real: BufferFactory,
    ) : BufferFactory by real {
        override fun allocate(
            size: ByteCount,
            byteOrder: ByteOrder,
        ): PlatformBuffer = real.allocate((size.toIntClamped() * 4).bytes, byteOrder)
    }
}
