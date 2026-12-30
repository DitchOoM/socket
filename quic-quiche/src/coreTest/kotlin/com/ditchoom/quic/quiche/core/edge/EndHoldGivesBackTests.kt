package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.quic.QuicStreamId
import com.ditchoom.quic.quiche.QuicheConn
import com.ditchoom.quic.quiche.StubQuicheApi
import com.ditchoom.quic.quiche.core.conn.EndHold
import com.ditchoom.quic.quiche.core.life.QuicheConnRef
import com.ditchoom.quic.quiche.core.observe.testDriverActions
import com.ditchoom.quic.quiche.core.stream.HeldFor
import com.ditchoom.quic.quiche.core.stream.StreamIo
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

/** The chunk the end hold made to read a stream out into goes back to its factory when the read itself throws. */
class EndHoldGivesBackTests {
    private val api =
        object : com.ditchoom.quic.quiche.QuicheApi by StubQuicheApi() {
            override fun connStreamRecvStep(
                conn: QuicheConn,
                streamId: QuicStreamId,
                buf: Long,
                bufLen: Int,
            ): com.ditchoom.quic.quiche.StreamRecvStep = throw IllegalStateException("planted in a stream read")
        }
    private val q = QuicheConnRef(api, QuicheConn(1L))

    @Test
    fun aStreamReadThatThrowsLeavesNoChunkOut() {
        val factory = TrackedFactory()
        val hold = EndHold(StreamIo(q, testDriverActions()), factory)
        assertFailsWith<IllegalStateException> { hold.stream(QuicStreamId(0L), HeldFor.Reads) }
        assertEquals(0, factory.live(), "the chunk made for the read is back")
    }
}
