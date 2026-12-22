package com.ditchoom.quic.quiche.core.conn

import com.ditchoom.quic.QuicError
import com.ditchoom.quic.quiche.StubQuicheApi
import com.ditchoom.quic.quiche.core.edge.CloseWork
import com.ditchoom.quic.quiche.core.life.ConnEnd
import com.ditchoom.quic.quiche.core.life.Life
import com.ditchoom.quic.quiche.core.testing.ConnRig
import com.ditchoom.quic.quiche.core.udp.SocketFault
import com.ditchoom.quic.quiche.core.udp.Thrown
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.time.Duration.Companion.nanoseconds

/**
 * A connection whose socket dies after its close ran ends with its close handed to quiche and its linger still to keep. The loop
 * must be asked to serve it once more, so it writes or drops the close, arms the linger and the endpoint leaves; with the loop
 * out of passes nothing else would, and a lent channel's io (its pump, 64 slots) is never given back. The loop-busy lent-channel
 * test in ListenerGivesBuffersBackTests names this state but reaches it only when two threads happen to land in one order; here
 * the order is fixed and the ask to the loop is the connection's own count of it.
 */
class ConnEndedWhileLingeringTests {
    @Test
    fun aSocketThatDiesOnceTheCloseRanLeavesTheLoopAskedToServeTheLingeringConnection() {
        val rig = ConnRig(StubQuicheApi().apply { connTimeout = DRAIN.nanoseconds })
        rig.pass(0)
        rig.conn.submit(CloseWork(QuicError.NoError))
        rig.pass(0)
        assertEquals(0, rig.counts.endsLeftToLoop, "precondition: nothing asked the loop for an ended connection yet")

        rig.conn.endWithLoop(ConnEnd.SocketFailed(SocketFault.Unnamed(Thrown(IllegalStateException("socket closed")))))

        assertIs<Life.Lingering>(rig.conn.life(), "precondition: the end left a close to send and a linger to keep")
        assertEquals(1, rig.counts.endsLeftToLoop, "the loop was asked to serve the lingering connection once more")
    }

    private companion object {
        const val DRAIN = 180_000_000L
    }
}
