package com.ditchoom.socket.quic.core.edge

import com.ditchoom.socket.quic.core.loop.DatagramClass
import com.ditchoom.socket.quic.core.sched.CallerLanes
import com.ditchoom.socket.quic.core.sched.CallerSend
import com.ditchoom.socket.quic.core.sched.SendRule
import com.ditchoom.socket.quic.core.sched.laneCount
import com.ditchoom.socket.quic.core.udp.BatchLimits
import com.ditchoom.socket.quic.core.udp.ReceiveBuffer
import com.ditchoom.socket.quic.core.udp.SendBatch

/**
 * A server's datagram memory, each piece holding a datagram of its [DatagramClass]: the loop's send batch, the caller
 * lanes' and the receive slots, all drawn from the setup's [EdgeMemory].
 */
internal class ServerBatches(
    memory: EdgeMemory,
    datagrams: DatagramClass,
    port: ServerPort,
    sends: SendRule,
) {
    val limits = BatchLimits(maxDatagrams = MAX_BATCH, maxDatagramSize = datagrams.bytes)
    val callerLimits = BatchLimits(maxDatagrams = CALLER_BATCH, maxDatagramSize = datagrams.bytes)
    val send = SendBatch(memory.native(limits.maxDatagrams * limits.maxDatagramSize), limits)
    val lanes: CallerLanes =
        port.lanesOf(sends.laneCount(CALLER_LANES)) { i ->
            CallerSend(i, SendBatch(memory.native(callerLimits.maxDatagrams * datagrams.bytes), callerLimits, lane = i + 1))
        }
    val receive = List(limits.maxDatagrams) { ReceiveBuffer(it, memory.native(datagrams.receiveSlotBytes)) }

    private companion object {
        const val MAX_BATCH = 64
        const val CALLER_LANES = 16
        const val CALLER_BATCH = 16
    }
}
