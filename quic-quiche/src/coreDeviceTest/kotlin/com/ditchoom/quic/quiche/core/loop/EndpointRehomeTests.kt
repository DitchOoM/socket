package com.ditchoom.quic.quiche.core.loop

import com.ditchoom.quic.QuicError
import com.ditchoom.quic.quiche.PathKey
import com.ditchoom.quic.quiche.StubQuicheApi
import com.ditchoom.quic.quiche.core.edge.CloseWork
import com.ditchoom.quic.quiche.core.life.ConnEnd
import com.ditchoom.quic.quiche.core.life.Life
import com.ditchoom.quic.quiche.core.testing.ConnRig
import com.ditchoom.quic.quiche.core.testing.FakeIo
import com.ditchoom.quic.quiche.core.testing.TEST_NETWORK
import com.ditchoom.quic.quiche.core.time.RttPrior
import com.ditchoom.quic.quiche.core.udp.Beside
import com.ditchoom.quic.quiche.core.udp.CarryingSocketClosed
import com.ditchoom.quic.quiche.core.udp.SocketFault
import com.ditchoom.quic.quiche.core.udp.SocketProbe
import com.ditchoom.quic.quiche.core.udp.SocketTicket
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

/**
 * A socket whose network changed under it is reopened on the loop, and its connection sends from the new socket in
 * the same pass instead of waiting out a backed-off timer. Over a scripted quiche, a fake socket and virtual time.
 */
class EndpointRehomeTests {
    private val ms = 1_000_000L

    /**
     * A rehome of a socket that is still open changes nothing on the loop: the socket carries on, and what moves the
     * connection to the new network is the move the edge asks for (a socket beside it, on a port of its own).
     */
    @Test
    fun aRehomeOfAnOpenSocketLeavesItCarryingAndEndsNothing() {
        val api = StubQuicheApi().apply { connTimeout = 8.seconds }
        val io = FakeIo()
        val rig = ConnRig(api, io = io)
        rig.pass(0)

        rig.rehome()
        rig.pass(10 * ms)

        assertEquals(0, io.closes, "an open socket was closed for a rehome")
        assertEquals(emptyList(), rig.sink.ended)
        assertEquals(SocketTicket.FIRST, rig.carried.read().ticket)
    }

    @Test
    fun aRehomeOfASocketTheOsClosedEndsItsConnectionWithWhy() {
        val io = FakeIo()
        io.probeAnswer = SocketProbe.Closed
        val rig = ConnRig(StubQuicheApi(), io = io)
        rig.pass(0)

        rig.rehome()
        rig.pass(1 * ms)

        val fault = assertIs<SocketFault.ReopenRefused>(assertIs<ConnEnd.SocketFailed>(rig.sink.ended.single()).fault)
        assertIs<CarryingSocketClosed>(fault.thrown.throwable)
    }

    /** A connection past its close point is ended by no rehome: quiche holds its close on the socket it has. */
    @Test
    fun aRehomeAfterTheCloseEndsNothing() {
        val io = FakeIo()
        io.probeAnswer = SocketProbe.Closed
        val rig = ConnRig(StubQuicheApi(), io = io)
        rig.pass(0)
        rig.conn.submit(CloseWork(QuicError.NoError))
        rig.pass(1 * ms)
        assertIs<Life.Closing>(rig.conn.life(), "precondition: the connection is closing")

        rig.rehome()
        rig.pass(2 * ms)

        assertTrue(
            rig.sink.ended.none { it is ConnEnd.SocketFailed },
            "a rehome past the close point ended the connection: ${rig.sink.ended}",
        )
    }

    /** A promotion the loop runs after the connection's close point publishes nothing: nothing reads where it went. */
    @Test
    fun aPromotionAfterTheCloseIsNotPublished() {
        val io = FakeIo().apply { besideAnswer = Beside.Opened(PathKey(4, 0, 0L, 0x7F000002L)) }
        val rig = ConnRig(StubQuicheApi(), io = io)
        rig.pass(0)
        val second = SocketTicket.FIRST.next()
        rig.loop.move(rig.endpoint, second, PathKey(4, 0, 0L, 0L), RttPrior.CONFIGURED, TEST_NETWORK)
        rig.pass(1 * ms)
        rig.conn.submit(CloseWork(QuicError.NoError))
        rig.pass(2 * ms)
        assertIs<Life.Closing>(rig.conn.life(), "precondition: the connection is closing")

        rig.loop.promote(rig.endpoint, second)
        rig.pass(3 * ms)

        assertEquals(SocketTicket.FIRST, rig.carried.read().ticket, "a promotion past the close point was published")
    }
}
