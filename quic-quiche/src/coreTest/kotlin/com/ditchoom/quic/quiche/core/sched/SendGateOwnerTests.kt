package com.ditchoom.quic.quiche.core.sched

import com.ditchoom.io.datagram.DatagramRefusal
import com.ditchoom.io.loop.Nanos
import com.ditchoom.quic.quiche.SendTarget
import com.ditchoom.quic.quiche.core.loop.LoopFlight
import com.ditchoom.quic.quiche.core.testing.FakeIo
import com.ditchoom.quic.quiche.core.testing.FakePoller
import com.ditchoom.quic.quiche.core.testing.RecordingWork
import com.ditchoom.quic.quiche.core.testing.VirtualClock
import com.ditchoom.quic.quiche.core.testing.loopOver
import com.ditchoom.quic.quiche.core.testing.nativeBytes
import com.ditchoom.quic.quiche.core.udp.BatchLimits
import com.ditchoom.quic.quiche.core.udp.BatchSent
import com.ditchoom.quic.quiche.core.udp.SendBatch
import com.ditchoom.quic.quiche.core.udp.SocketTicket
import com.ditchoom.trace.TraceEvent
import kotlin.test.Test
import kotlin.test.assertEquals

/** The send gate is the carrying socket's: a datagram that another socket took says nothing of the carrying one's room. */
class SendGateOwnerTests {
    private val loop = loopOver(FakePoller(), VirtualClock())
    private val io = FakeIo()
    private val port = SendPort(io, loop.port, CallerLanes.None, RecordingWork(), loop.counts, loop.callerCounts)
    private val flight = LoopFlight(START)

    /** The carrying socket refuses what is sent from it, after the others took theirs. */
    private fun sends(
        from: List<SocketTicket>,
        taken: BatchSent,
    ) {
        val batch = SendBatch(nativeBytes(from.size * 1500), BatchLimits(from.size, 1500))
        from.forEach { batch.commit(100, START.value, SendTarget.ConnectedPeer, it) }
        io.onSend = { taken }
        port.flush(batch, flight.ring, START)
    }

    private fun gates() = flight.events().filterIsInstance<TraceEvent.SendGate>().map { it.state }

    @Test
    fun aProbeThatAnotherSocketTookDoesNotOpenIt() {
        sends(listOf(SocketTicket.FIRST), BatchSent.UpTo(0, FULL))
        assertEquals(listOf("Full"), gates(), "precondition: the carrying socket refused")
        sends(listOf(BESIDE, SocketTicket.FIRST), BatchSent.UpTo(1, FULL))
        sends(listOf(BESIDE), BatchSent.All)
        assertEquals(listOf("Full"), gates(), "the gate moved though the carrying socket took nothing")
    }

    @Test
    fun aDatagramTheCarryingSocketTookOpensIt() {
        sends(listOf(SocketTicket.FIRST), BatchSent.UpTo(0, FULL))
        sends(listOf(BESIDE, SocketTicket.FIRST), BatchSent.All)
        assertEquals(listOf("Full", "Open"), gates())
    }

    private companion object {
        val START = Nanos(1_000L)
        val BESIDE = SocketTicket(SocketTicket.FIRST.value + 1)
        val FULL = DatagramRefusal.NotNow.WouldBlock
    }
}
