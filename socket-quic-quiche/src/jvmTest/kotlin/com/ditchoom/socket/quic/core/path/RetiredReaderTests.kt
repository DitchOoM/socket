package com.ditchoom.socket.quic.core.path

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.UnsafeMemory
import com.ditchoom.socket.quic.QUIC_ISSUED_CONN_ID_LEN
import com.ditchoom.socket.quic.QuicheApi
import com.ditchoom.socket.quic.QuicheConn
import com.ditchoom.socket.quic.RETIRED_SCID_SLOT_BYTES
import com.ditchoom.socket.quic.StubQuicheApi
import com.ditchoom.socket.quic.core.life.QuicheConnRef
import kotlin.test.Test
import kotlin.test.assertEquals

/** quiche drains every retired id in one call, so the reader takes as many as quiche holds, however many that is. */
class RetiredReaderTests {
    @Test
    fun moreRetiredIdsThanTheFirstScratchHoldsAreAllRead() {
        val quiche = ManyRetired(RETIRED)
        val reader = RetiredReader(BufferFactory.Default)
        try {
            val ids = reader.read(QuicheConnRef(quiche, QuicheConn(1L)))
            assertEquals((1L..RETIRED.toLong()).toList(), ids.map { it.c1 }, "an id past the first 32 slots was lost")
            assertEquals(0, quiche.retiredScidsLeft)
        } finally {
            reader.free()
        }
    }

    private class ManyRetired(
        var retiredScidsLeft: Int,
        stub: StubQuicheApi = StubQuicheApi(),
    ) : QuicheApi by stub {
        override fun connRetiredScids(conn: QuicheConn): Int = retiredScidsLeft

        override fun connDrainRetiredScids(
            conn: QuicheConn,
            out: Long,
            maxIds: Int,
        ): Int {
            val yielded = retiredScidsLeft
            for (slot in 0 until minOf(yielded, maxIds)) {
                val at = out + slot.toLong() * RETIRED_SCID_SLOT_BYTES
                UnsafeMemory.putByte(at, QUIC_ISSUED_CONN_ID_LEN.toByte())
                for (i in 0 until QUIC_ISSUED_CONN_ID_LEN) UnsafeMemory.putByte(at + 1 + i, 0)
                UnsafeMemory.putByte(at + QUIC_ISSUED_CONN_ID_LEN, (slot + 1).toByte())
            }
            retiredScidsLeft = 0
            return yielded
        }
    }

    private companion object {
        const val RETIRED = 40
    }
}
