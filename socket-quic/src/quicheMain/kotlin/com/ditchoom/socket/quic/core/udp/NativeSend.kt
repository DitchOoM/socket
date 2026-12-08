package com.ditchoom.socket.quic.core.udp

import com.ditchoom.socket.quic.NetShim
import com.ditchoom.socket.quic.ReplySource
import com.ditchoom.socket.quic.SendTarget
import com.ditchoom.socket.quic.SocketRefusal

/**
 * The send half of [NativeIo]: a batch's lengths, targets and reply sources go into its lane's native records
 * ([sendRecords], one per lane by [SendBatch.lane]) and `qnet` is handed the batch's own memory, one call per run of
 * datagrams for the same socket: a client's carrying or second socket ([SendFrom.Pair]), or the server socket a
 * datagram's ticket names in its [SocketTable] ([SendFrom.Table]). Safe from any thread, one thread per lane. A device
 * that refuses segmented sends steps [mode] down to [BatchCapability.Multi] for good; a link whose MTU is below a
 * datagram size (EMSGSIZE) sends that batch without segments, and takes segments only for smaller datagrams after
 * ([segmentLimit]). A kernel that refuses the batched call itself while it takes the same datagram sent alone steps the
 * socket to one datagram per call for good ([SendCalls]); every datagram of the refused batch is kept.
 */
internal class NativeSend(
    private val shim: NetShim,
    private val socket: NativeSocket,
    private val sendRecords: List<NativeBytes>,
    private val mode: CapabilityCell,
    private val sendFrom: SendFrom = SendFrom.Pair,
) {
    private val segmentLimit = SegmentLimit()
    private val calls = SendCallsCell()

    /** Whether this socket's sends are batched as probed, or went one per call once the batched call was refused. */
    val sendCalls: SendCalls get() = calls.load()

    fun send(batch: SendBatch): SendBatchResult {
        val count = batch.pending
        val records = sendRecords[batch.lane]
        var longest = 0
        for (n in 0 until count) {
            val at = n * NativeIo.SEND_RECORD
            val length = batch.lengthOf(n)
            if (length > longest) longest = length
            records.putInt(at, length)
            when (val target = batch.targetOf(n)) {
                is SendTarget.ConnectedPeer -> {
                    records.putInt(at + TARGET, 0)
                    records.putInt(at + NativeIo.SEND_SOURCE, 0)
                }
                is SendTarget.ServerReply -> {
                    putRecord(records, at + TARGET, target.to)
                    when (val source = target.from) {
                        is ReplySource.Recorded -> putRecord(records, at + NativeIo.SEND_SOURCE, source.key)
                        is ReplySource.Undecodable -> records.putInt(at + NativeIo.SEND_SOURCE, 0)
                    }
                }
            }
        }
        return when (val from = sendFrom) {
            is SendFrom.Pair -> sendOnPair(batch, records, count, longest)
            is SendFrom.Table -> sendOnTable(from.table, batch, records, count, longest)
        }
    }

    /** A client's runs: the carrying socket's, the second's best effort, and none for a socket that is gone. */
    private fun sendOnPair(
        batch: SendBatch,
        records: NativeBytes,
        count: Int,
        longest: Int,
    ): SendBatchResult {
        var taken = 0
        while (taken < count) {
            val run = batch.runFrom(taken)
            val pair = socket.pair()
            val ticket = batch.socketOf(taken)
            if (ticket == pair.carrying()) {
                when (val sent = sendRun(batch, records, taken, run, longest, pair.cell(), pair.family(), SendSource.Named)) {
                    is SendBatchResult.AllTaken -> taken += run
                    is SendBatchResult.Partial -> return SendBatchResult.Partial(taken + sent.taken, sent.why)
                }
            } else {
                // A datagram for the second socket is best effort, and one for a socket that is gone goes nowhere.
                when (pair) {
                    is NativePair.Two ->
                        if (pair.second.ticket == ticket) {
                            sendRun(batch, records, taken, run, longest, pair.second.cell, pair.second.family, SendSource.Named)
                        }
                    // A left descriptor is read, never written.
                    is NativePair.One, is NativePair.Draining -> Unit
                }
                taken += run
            }
        }
        return SendBatchResult.AllTaken
    }

    /**
     * A server's runs, each through the socket its ticket names in [table]; a ticket whose socket was retired, before
     * the run or under it, sends the rest of the run through the listener: every datagram names its addresses, so the
     * listener reaches the same peer.
     */
    private fun sendOnTable(
        table: SocketTable,
        batch: SendBatch,
        records: NativeBytes,
        count: Int,
        longest: Int,
    ): SendBatchResult {
        var taken = 0
        while (taken < count) {
            val run = batch.runFrom(taken)
            val held =
                when (val slot = table.at(batch.socketOf(taken))) {
                    is SocketSlot.Held -> slot
                    is SocketSlot.Empty -> table.listener
                }
            // The listener names each reply's source as it always has; a socket beside it is bound or connected to it.
            val source = if (held === table.listener) SendSource.Named else SendSource.of(held.scope)
            when (val sent = sendRun(batch, records, taken, run, longest, held.cell, held.family, source)) {
                is SendBatchResult.AllTaken -> taken += run
                is SendBatchResult.Partial ->
                    if (held !== table.listener && sent.why is UdpError.Replaced) {
                        // Retired under this sender: the table no longer names it, so the next look finds the listener.
                        taken += sent.taken
                    } else {
                        return SendBatchResult.Partial(taken + sent.taken, sent.why)
                    }
            }
        }
        return SendBatchResult.AllTaken
    }

    /** Sends the [count] datagrams from the [skip]th on through [cell]'s descriptor, of [family], their sources as [source] says. */
    private fun sendRun(
        batch: SendBatch,
        records: NativeBytes,
        skip: Int,
        count: Int,
        longest: Int,
        cell: DescriptorCell,
        family: Int,
        source: SendSource,
    ): SendBatchResult {
        var taken = 0
        while (true) {
            val capability =
                when (calls.load()) {
                    is SendCalls.AsProbed -> mode.load()
                    is SendCalls.OneByOne -> BatchCapability.OneByOne
                }
            val segmented = capability is BatchCapability.Segmented && capability.send is Gso.On && segmentLimit.allows(longest)
            val used = if (segmented) capability else unsegmented(capability)
            val result = sendFrom(batch, records, skip + taken, count - taken, used, cell, family, source)
            if (result and NativeResult.SEGMENT_REFUSED != 0L) mode.stepDown(capability)
            val went = NativeResult.count(result)
            taken += went
            val code = NativeResult.code(result)
            if (code == 0) return SendBatchResult.AllTaken
            val error = NativeResult.errorOf(code)
            if (segmented && error is UdpError.MessageTooLarge) {
                // The link's MTU is below this datagram size: send the rest without segments, and remember the size.
                segmentLimit.refuse(longest)
                continue
            }
            if (went == 0 &&
                used !is BatchCapability.OneByOne &&
                SendCallsCell.refusedBy(SocketRefusal.of(code)) == RefusedBy.CallOrDatagram
            ) {
                // The batched call may be what the kernel refuses: the datagram alone says which.
                val alone = sendFrom(batch, records, skip + taken, 1, BatchCapability.OneByOne, cell, family, source)
                if (NativeResult.count(alone) == 1) {
                    calls.refuseBatched(SocketRefusal.of(code))
                    taken++
                    if (taken == count) return SendBatchResult.AllTaken
                    continue
                }
                return SendBatchResult.Partial(taken, NativeResult.errorOf(NativeResult.code(alone)))
            }
            return SendBatchResult.Partial(taken, error)
        }
    }

    private fun sendFrom(
        batch: SendBatch,
        records: NativeBytes,
        skip: Int,
        count: Int,
        capability: BatchCapability,
        cell: DescriptorCell,
        family: Int,
        source: SendSource,
    ): Long =
        cell.use(
            call = { fd ->
                shim.udpSend(
                    fd,
                    family,
                    modeOf(capability) or source.bits,
                    batch.storage.address + batch.offsetOf(skip),
                    batch.limits.maxDatagramSize,
                    records.address + skip * NativeIo.SEND_RECORD,
                    count,
                    segmentsOf(capability),
                )
            },
            replacing = { NativeResult.REPLACED },
            // A cell no longer the socket's carrying one, or second, was replaced under this sender: its datagrams drop.
            closed = { if (cell === socket.pair().cell()) NativeResult.CLOSED else NativeResult.REPLACED },
        )

    private companion object {
        const val TARGET = 8
    }
}

/** How a send's socket treats each record's source, as the bits `qn_udp_send`'s mode carries above `QN_SOURCE_SHIFT`. */
internal enum class SendSource(
    val bits: Int,
) {
    /** Named in each datagram (PKTINFO): an unconnected socket on the wildcard, or a client's. */
    Named(0 shl SHIFT),

    /** Left out: the socket is bound to it. */
    Bound(1 shl SHIFT),

    /** Left out with the target: the socket is connected to both. */
    Connected(2 shl SHIFT),
    ;

    companion object {
        /** How a socket of [scope] beside a listener sends. */
        fun of(scope: SocketScope): SendSource =
            when (scope) {
                is SocketScope.Wildcard -> Named
                is SocketScope.Local -> Bound
                is SocketScope.Tuple -> Connected
            }
    }
}

/** `QN_SOURCE_SHIFT`. */
private const val SHIFT = 8

/** Which sockets a [NativeSend] sends from. */
internal sealed interface SendFrom {
    /** A client's: the carrying socket and the second beside it, as its [NativeSocket.pair] names them. */
    data object Pair : SendFrom

    /** A server's: the listener and the sockets beside it, as [table] names them. */
    class Table(
        val table: SocketTable,
    ) : SendFrom
}

/** [capability] without segments: the same socket's message-per-datagram batching. */
private fun unsegmented(capability: BatchCapability): BatchCapability =
    when (capability) {
        is BatchCapability.Segmented -> BatchCapability.Multi(capability.maxDatagrams)
        is BatchCapability.Multi, is BatchCapability.OneByOne -> capability
    }

/** `QN_IO_*`: how `qnet` sends or receives under [capability]. */
internal fun modeOf(capability: BatchCapability): Int =
    when (capability) {
        is BatchCapability.OneByOne -> 0
        is BatchCapability.Multi -> 1
        is BatchCapability.Segmented ->
            when (capability.send) {
                is Gso.On -> 2
                is Gso.Off -> 1
            }
    }

private fun segmentsOf(capability: BatchCapability): Int =
    when (capability) {
        is BatchCapability.OneByOne, is BatchCapability.Multi -> 1
        is BatchCapability.Segmented ->
            when (val gso = capability.send) {
                is Gso.On -> gso.maxSegments
                is Gso.Off -> 1
            }
    }
