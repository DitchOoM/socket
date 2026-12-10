package com.ditchoom.quic.quiche.core.udp

import com.ditchoom.quic.quiche.NetShim
import com.ditchoom.quic.quiche.PathKey
import com.ditchoom.quic.quiche.core.observe.LoopOnly
import com.ditchoom.quic.quiche.core.pool.Pooled
import com.ditchoom.quic.quiche.core.pool.Taken

/** Which of a socket's descriptors a receive reads: the carrying one, the second one beside it, or a listener's [Sibling]. */
internal sealed interface ReceiveOn {
    data object Carrying : ReceiveOn
}

/**
 * The receive half of [NativeIo], the loop's alone: it hands `qnet` the records of the batch's armed [ReceiveSlots],
 * which keep their buffers between receives, and `qnet` answers how many datagrams came, exactly, and what stopped it.
 * A socket with `UDP_GRO` on ([Receiving.Coalesced]) reads one `recvmmsg` per call and `qnet` splits each message into
 * the batch's slots, so what is handed on is the datagrams as the sender sent them; whole messages that did not fit
 * wait inside `qnet` and the result says so ([ReceiveBatchResult.GotWithBacklog]). A datagram larger than its slot is
 * never handed up: its slot stays armed and the batch counts it ([ReceiveBatch.truncated]).
 */
@LoopOnly
internal class NativeReceive(
    private val shim: NetShim,
    private val socket: NativeSocket,
    /** The loop's receive records, [NativeIo.RECV_RECORD] bytes per datagram a receive may take. */
    private val receiveRecords: NativeBytes,
    private val mode: CapabilityCell,
    private val peers: PeerKeys,
) {
    private var lastAt: ArrivedOn = ArrivedOn.Unreported

    /** Receives from the socket [on] names. */
    fun receive(
        into: ReceiveBatch,
        on: ReceiveOn,
    ): ReceiveBatchResult {
        val count = into.slots.arm(receiveRecords)
        if (count == 0) return ReceiveBatchResult.Nothing
        val cell =
            when (on) {
                is ReceiveOn.Carrying -> socket.cell
                is SecondDescriptor -> on.cell
                is Sibling -> on.cell
            }
        val result =
            cell.use(
                call = { fd -> readInto(fd, count, into.limits.maxDatagramSize) },
                replacing = { 0L },
                closed = { NativeResult.CLOSED },
            )
        val got = NativeResult.count(result)
        for (i in 0 until got) {
            val at = i * NativeIo.RECV_RECORD
            if (receiveRecords.intAt(at + NativeIo.RECV_OUTCOME) == NativeIo.RECV_TRUNCATED) {
                into.truncated()
                continue
            }
            when (val buffer = into.slots.handUp(i)) {
                is ReceiveBuffer ->
                    into.received(buffer, receiveRecords.intAt(at + LENGTH), keyAt(at + SOURCE), arrivedAt(at + NativeIo.RECV_DEST, on))
                // A datagram reported past the armed slots cannot be: `qnet` fills at most the records it was given.
                is Taken.Empty, is Pooled -> Unit
            }
        }
        val code = NativeResult.code(result)
        return when {
            code != 0 -> ReceiveBatchResult.Failed(NativeResult.errorOf(code))
            got > 0 && result and NativeResult.BACKLOG != 0L -> ReceiveBatchResult.GotWithBacklog
            // A read takes datagrams until the socket has none or its room is full (a coalescing one counts the room in
            // datagrams after splitting, and says when messages wait), so a short one found the socket empty.
            got in 1 until count -> ReceiveBatchResult.GotLast
            got > 0 -> ReceiveBatchResult.Got
            else -> ReceiveBatchResult.Nothing
        }
    }

    /** One `qnet` receive into the first [count] records: a coalescing socket's read is split into datagrams there. */
    private fun readInto(
        fd: Int,
        count: Int,
        size: Int,
    ): Long =
        when (socket.receiving) {
            is Receiving.Coalesced -> shim.udpRecvCoalesced(fd, receiveRecords.address, count, size)
            is Receiving.PerDatagram -> shim.udpRecv(fd, modeOf(mode.load()), receiveRecords.address, count, size)
        }

    private fun keyAt(offset: Int): PathKey =
        peers.keyOf(
            receiveRecords.intAt(offset),
            receiveRecords.intAt(offset + 4),
            receiveRecords.longAt(offset + 8),
            receiveRecords.longAt(offset + 16),
        )

    /**
     * The local address the datagram was sent to, on the socket's port, when `qnet` reports it (a wildcard server's
     * socket does); built once per run of datagrams to one address.
     */
    private fun arrivedAt(
        offset: Int,
        on: ReceiveOn,
    ): ArrivedOn {
        // A sibling is bound to one address, which every datagram it reads was sent to.
        if (on is Sibling) return on.arrived
        val family = receiveRecords.intAt(offset)
        if (family == 0) return ArrivedOn.Unreported
        val port =
            when (on) {
                is ReceiveOn.Carrying -> socket.local.port
                is SecondDescriptor -> on.local.port
                is Sibling -> on.arrived.local.port
            }
        val hi = receiveRecords.longAt(offset + 8)
        val lo = receiveRecords.longAt(offset + 16)
        when (val last = lastAt) {
            is ArrivedOn.At ->
                if (last.local.family == family && last.local.port == port && last.local.hi == hi && last.local.lo == lo) {
                    return last
                }
            is ArrivedOn.Unreported -> Unit
        }
        return ArrivedOn.At(PathKey(family, port, hi, lo)).also { lastAt = it }
    }

    private companion object {
        const val LENGTH = 8
        const val SOURCE = 16
    }
}
