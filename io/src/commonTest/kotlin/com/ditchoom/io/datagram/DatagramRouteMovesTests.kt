@file:OptIn(InternalIoApi::class, ExperimentalSansIoApi::class)

package com.ditchoom.io.datagram

import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.testkit.datagram.VirtualDatagramNet
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.Nanos
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

/** A machine that owns the route (an ICE nomination) moves the epoch itself; the link's own moves still count. */
class DatagramRouteMovesTests {
    private val memory = TestMemory()
    private val local = PeerKey.v4(5000, 0x0A000101u)

    @AfterTest
    fun giveBack() = memory.releaseAll()

    private class Watcher(
        private val local: PeerKey,
    ) : Recording() {
        val epochs = ArrayList<PathEpoch>()
        var moveRoute = false

        override fun onDatagram(
            from: PeerKey,
            on: PeerKey,
            payload: com.ditchoom.buffer.ReadBuffer,
            mark: Ecn,
            now: Nanos,
        ) = Unit

        override fun onFlush(
            out: DatagramOutlet,
            now: Nanos,
        ): DatagramWake {
            if (moveRoute) {
                moveRoute = false
                out.routeChanged(local)
            }
            epochs += out.pathEpoch(local)
            return DatagramWake.Idle
        }
    }

    @Test
    fun theMachineMovingTheRouteGivesANewEpochOnceAndTheLinksOwnMoveStillCounts() {
        val net = VirtualDatagramNet(memory)
        val link = net.link(local)
        val machine = Watcher(local)
        val host = DatagramHost(machine, memory)
        host.add(local, link)
        host.turn(Nanos(0))
        host.turn(Nanos(1))
        assertEquals(machine.epochs[0], machine.epochs[1], "nothing moved")

        machine.moveRoute = true
        host.turn(Nanos(2))
        host.turn(Nanos(3))
        assertNotEquals(machine.epochs[1], machine.epochs[2], "the machine said the route moved")
        assertEquals(machine.epochs[2], machine.epochs[3], "once")
        assertEquals(1, machine.epochs[2].changes - machine.epochs[0].changes)

        link.changeRoute(1400)
        host.turn(Nanos(4))
        assertEquals(2, machine.epochs[4].changes - machine.epochs[0].changes, "the link's move adds to the machine's")
        assertTrue(machine.epochs[4] != machine.epochs[3])
    }
}
