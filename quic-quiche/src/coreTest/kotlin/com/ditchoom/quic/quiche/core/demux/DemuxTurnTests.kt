package com.ditchoom.quic.quiche.core.demux

import com.ditchoom.io.loop.Nanos
import com.ditchoom.quic.quiche.QuicheAccept
import com.ditchoom.quic.quiche.QuicheApi
import com.ditchoom.quic.quiche.QuicheConfig
import com.ditchoom.quic.quiche.QuicheConn
import com.ditchoom.quic.quiche.QuicheSendInfo
import com.ditchoom.quic.quiche.SendTarget
import com.ditchoom.quic.quiche.StubQuicheApi
import com.ditchoom.quic.quiche.core.demux.ServerRig.Companion.initial
import com.ditchoom.quic.quiche.core.demux.ServerRig.Companion.peer
import com.ditchoom.quic.quiche.core.sched.StreamSteer
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** How a server's connections share the batches of a pass, when some have more to send than a batch or a pass takes. */
class DemuxTurnTests {
    /** quiche whose connections, numbered from 0 as they are accepted, each send what [owed] says and then close if in [closing]. */
    private class OwingApi : QuicheApi by StubQuicheApi() {
        val owed = HashMap<Int, Int>()
        val closing = HashSet<Int>()
        private var accepted = 0

        override fun accept(
            scidAddr: Long,
            scidLen: Int,
            odcidAddr: Long,
            odcidLen: Int,
            localAddr: Long,
            localAddrLen: Int,
            peerAddr: Long,
            peerAddrLen: Int,
            config: QuicheConfig,
        ): QuicheAccept = QuicheAccept.of((++accepted).toLong())

        override fun connSend(
            conn: QuicheConn,
            buf: Long,
            bufLen: Int,
            sendInfo: QuicheSendInfo,
        ): Int {
            val left = owed[conn.number] ?: 0
            if (left == 0) return 0
            owed[conn.number] = left - 1
            return DATAGRAM
        }

        override fun connIsClosed(conn: QuicheConn): Boolean = conn.number in closing

        override fun negotiateVersion(
            scidAddr: Long,
            scidLen: Int,
            dcidAddr: Long,
            dcidLen: Int,
            outAddr: Long,
            outLen: Int,
        ): Int = DATAGRAM

        private val QuicheConn.number get() = handle.toInt() - 1
    }

    private val api = OwingApi()

    /** A server with [count] connections, all quiet, that serves every one of them in its next pass. */
    private fun serverOf(count: Int): ServerRig {
        val rig = ServerRig(api)
        repeat(count) { rig.io.arrive(initial(BusyKit.dcid(1, it)), peer(it)) }
        rig.pass()
        assertEquals(count, rig.demux.connections)
        rig.io.sent.clear()
        rig.conns.forEach { it.start() }
        return rig
    }

    private fun ServerRig.sentTo(): List<Int> = io.sent.map { (it.target as SendTarget.ServerReply).to.port - peer(0).port }

    @Test
    fun aConnectionThatFillsEveryBatchLeavesRoomForTheOthersInEachPass() {
        val rig = serverOf(3)
        api.owed += mapOf(0 to ENDLESS, 1 to 1, 2 to ENDLESS)
        rig.pass()
        val sent = rig.sentTo()
        assertEquals(1, sent.count { it == 1 }, "datagrams of the one between the two that never stop")
        assertTrue(sent.count { it == 2 } >= sent.size / 3, "the last has its share: ${sent.count { it == 2 }} of ${sent.size}")
    }

    @Test
    fun fullBatchesThatTakeLongEndThePass() {
        val rig = serverOf(1)
        api.owed[0] = ENDLESS
        rig.clock.at = Nanos(ONE_SECOND)
        rig.io.onSend = { rig.clock.at = Nanos(rig.clock.at.value + StreamSteer.LONG_STEP_NANOS) }
        rig.pass(ONE_SECOND)
        assertEquals(2 * BATCH, rig.io.sent.size, "the batch that took a long step, and the one that found it had")
    }

    @Test
    fun oneThatFoundTheBatchFullIsTheFirstOfTheNext() {
        val rig = serverOf(2)
        api.owed += mapOf(0 to 1, 1 to 1)
        repeat(BATCH) { rig.io.arrive(initial(BusyKit.dcid(2, it), version = 0x1a2a3a4a), peer(9)) }
        rig.pass()
        assertEquals(List(BATCH) { 9 } + listOf(0, 1), rig.sentTo())
    }

    /** Whichever connections end in a turn that began in the middle of the list, each of the others is served in it. */
    @Test
    fun aTurnThatBeginsInTheMiddleServesEachOneWhoeverEndsInIt() {
        for (ending in 0 until (1 shl PEERS)) {
            val api = OwingApi()
            val rig = ServerRig(api)
            repeat(PEERS) { rig.io.arrive(initial(BusyKit.dcid(1, it)), peer(it)) }
            rig.pass()
            rig.conns.forEach { it.start() }
            // The first two fill a batch each: the third batch begins with the third connection.
            api.owed += mapOf(0 to BATCH, 1 to BATCH)
            rig.io.sent.clear()
            var batches = 0
            rig.io.onSend = {
                if (++batches == 2) {
                    repeat(PEERS) { if (ending and (1 shl it) != 0) api.closing += it else api.owed[it] = 1 }
                }
            }
            rig.pass()
            val sent = rig.io.sent
            sent.subList(0, 2 * BATCH).clear()
            val runOn = (0 until PEERS).filter { ending and (1 shl it) == 0 }
            assertEquals(runOn, rig.sentTo().sorted(), "served, when $ending ended")
            assertEquals(runOn.size, rig.demux.connections, "still listed, when $ending ended")
        }
    }

    private companion object {
        const val DATAGRAM = 100
        const val BATCH = 64
        const val PEERS = 5
        const val ENDLESS = 100_000
        const val ONE_SECOND = 1_000_000_000L
    }
}
