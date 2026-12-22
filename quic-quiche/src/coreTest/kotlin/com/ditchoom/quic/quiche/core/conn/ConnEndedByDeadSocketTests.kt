package com.ditchoom.quic.quiche.core.conn

import com.ditchoom.quic.QuicError
import com.ditchoom.quic.quiche.StubQuicheApi
import com.ditchoom.quic.quiche.core.edge.CloseWork
import com.ditchoom.quic.quiche.core.life.ConnEnd
import com.ditchoom.quic.quiche.core.testing.ConnRig
import com.ditchoom.quic.quiche.core.udp.SocketFault
import com.ditchoom.quic.quiche.core.udp.Thrown
import kotlinx.coroutines.Runnable
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.time.Duration.Companion.nanoseconds

/**
 * A connection a dead socket ends, however far its close got, is served by the loop's next pass, so its endpoint leaves and
 * its release runs: nothing but a pass of the loop lets an ended connection's endpoint go.
 */
class ConnEndedByDeadSocketTests {
    private fun dead() = ConnEnd.SocketFailed(SocketFault.Unnamed(Thrown(IllegalStateException("socket closed"))))

    @Test
    fun aSocketThatDiesBeforeAnyCloseWasAskedLetsTheEndpointLeaveInTheNextPass() {
        var left = 0
        val rig = ConnRig(StubQuicheApi().apply { connTimeout = DRAIN.nanoseconds }, onLeft = Runnable { left++ })
        rig.pass(0)

        rig.conn.endWithLoop(dead())
        rig.pass(1)

        assertEquals(1, left, "the endpoint of a connection a dead socket ended left in the loop's next pass")
    }

    @Test
    fun aSocketThatDiesOnceTheCloseRanLetsTheEndpointLeaveOnceTheLingerIsOver() {
        var left = 0
        val api =
            StubQuicheApi().apply {
                emitOneDatagramOnClose = true
                connTimeout = DRAIN.nanoseconds
            }
        val rig = ConnRig(api, onLeft = Runnable { left++ })
        rig.pass(0)
        rig.conn.submit(CloseWork(QuicError.NoError))
        rig.pass(0)

        rig.conn.endWithLoop(dead())
        rig.pass(1)
        for (at in DRAIN + 2..DRAIN + 12) rig.pass(at)

        assertEquals(1, left, "the endpoint of a lingering connection a dead socket ended left once the linger passed")
    }

    private companion object {
        const val DRAIN = 180_000_000L
    }
}
