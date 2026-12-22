package com.ditchoom.quic.quiche.core.conn

import com.ditchoom.quic.LinkClass
import com.ditchoom.quic.QuicError
import com.ditchoom.quic.quiche.StubQuicheApi
import com.ditchoom.quic.quiche.core.edge.CloseWork
import com.ditchoom.quic.quiche.core.life.ConnEnd
import com.ditchoom.quic.quiche.core.life.Life
import com.ditchoom.quic.quiche.core.testing.ConnRig
import com.ditchoom.quic.quiche.core.time.WaitResolution
import com.ditchoom.quic.quiche.core.udp.SocketFault
import com.ditchoom.quic.quiche.core.udp.Thrown
import com.ditchoom.quic.quiche.tape.TapeBook
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.nanoseconds
import kotlin.time.Duration.Companion.seconds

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
        val before = rig.counts.servesQueuedOnLoop

        rig.conn.endWithLoop(ConnEnd.SocketFailed(SocketFault.Unnamed(Thrown(IllegalStateException("socket closed")))))

        assertIs<Life.Lingering>(rig.conn.life(), "precondition: the end left a close to send and a linger to keep")
        assertEquals(before + 1, rig.counts.servesQueuedOnLoop, "the loop was asked to serve the lingering connection once more")
    }

    /**
     * A connection that ended before its handshake did, whose close quiche has not let go, is served for that close alone. The bound
     * of the handshake falls due meanwhile and nothing runs it any more: it wakes nobody, where it would be due again at every pass.
     */
    @Test
    fun aHandshakesBoundThatPassesWhileAnEndedConnectionStillHoldsItsCloseWakesNobody() {
        val api =
            StubQuicheApi().apply {
                established = false
                connTimeout = 60.seconds
            }
        val bound = HandshakeRule.adaptive(80 * MS, 25 * MS, HandshakeBound.Bounded(10_000 * MS), LinkClass.Wifi)
        val rules = SlotRules.forWaits(WaitResolution(MS), bound, SlotRules.Default.close, mismatch = MismatchResponse.Fail)
        // The connection's calls on quiche go through the tape, so a red run keeps what quiche answered.
        val rig = ConnRig(TapeBook.api(api), rules = rules)
        rig.pass(0)
        rig.conn.submit(CloseWork(QuicError.NoError))
        rig.pass(5_000 * MS)
        rig.conn.endWithLoop(ConnEnd.SocketFailed(SocketFault.Unnamed(Thrown(IllegalStateException("socket closed")))))
        val past = 10_001 * MS
        val due = rig.pass(past).fold({ Long.MAX_VALUE }, { it })
        assertIs<Life.Lingering>(rig.conn.life(), "precondition: the close is still quiche's to send")
        assertTrue(due > past, "the loop is asked to pass again at $due, at $past")
        assertEquals(0L, rig.conn.counts.timer.arrearsRearms, "a re-arm found a wake already due")
    }

    private companion object {
        const val MS = 1_000_000L
        const val DRAIN = 180_000_000L
    }
}
