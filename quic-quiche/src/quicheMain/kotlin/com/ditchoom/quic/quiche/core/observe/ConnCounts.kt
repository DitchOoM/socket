@file:OptIn(ExperimentalAtomicApi::class)

package com.ditchoom.quic.quiche.core.observe

import com.ditchoom.io.loop.Published
import com.ditchoom.quic.DropReason
import com.ditchoom.quic.Dropped
import com.ditchoom.quic.QuicConnectionStats
import com.ditchoom.quic.QuicDatagramDrops
import com.ditchoom.quic.QuicStatsRead
import kotlin.concurrent.atomics.AtomicLongArray
import kotlin.concurrent.atomics.ExperimentalAtomicApi

/** What a connection did with the threads and datagrams that reached it: any thread counts, tests read. */
@Published
internal class ConnCounts(
    /** What the connection tells its observer: nothing, unless it was built under a watch. */
    val facts: ConnFacts = ConnFacts.Off,
) {
    /** What its timer did: counted only by whoever is inside, so plain fields; a test reads them between operations. */
    val timer = TimerCounts()

    /** One array for all of them: a connection has thirty, and a count of its own would be two objects each. */
    private val counts = AtomicLongArray(Count.entries.size)

    private fun add(
        which: Count,
        by: Long = 1L,
    ) = counts.fetchAndAddAt(which.ordinal, by).let { }

    private fun read(which: Count): Long = counts.loadAt(which.ordinal)

    private enum class Count {
        Entered,
        RefilledDry,
        Busy,
        Handed,
        ServesQueued,
        EndsLeft,
        WorkLeft,
        Copied,
        Dropped,
        Late,
        Resent,
        Overflowed,
        Refused,
        Mismatched,
        Evicted,
        ExpiredOut,
        Unsendable,
        ExpiredIn,
        DroppedAtClose,
        Unheld,
        OnLoop,
        ByReader,
        Overran,
        Demoted,
        Restored,
        Reprobed,
        CallbackBytes,
        CallbackSampled,
        CallbackCalls,
        CallbackOver,
    }

    /** Feeds after a dry write that moved queued RFC 9221 datagrams into quiche: each leads to one more call asking quiche for packets. */
    val datagramRefillsAfterDry: Long get() = read(Count.RefilledDry)

    /** Times a caller entered a free connection and served it on its own thread. */
    val enteredInPlace: Long get() = read(Count.Entered)

    /** Times a caller left work for the thread already inside. */
    val leftForHolder: Long get() = read(Count.Busy)

    /** Times the loop was asked to serve this connection (a serve not already queued): by work handed to it, a datagram, a timer, or an end that left a linger. */
    val servesQueuedOnLoop: Long get() = read(Count.ServesQueued)

    /** Times work reached a free connection and the loop was asked to serve it. */
    val handedToLoop: Long get() = read(Count.Handed)

    /** Times a caller that left a connection it had ended (or that lingers) asked the loop to serve it, so its endpoint can leave. */
    val endsLeftToLoop: Long get() = read(Count.EndsLeft)

    /** Times a caller that left at its bound with work still queued asked the loop to serve it: its own ask, which a timer's or a datagram's wake of the loop neither makes nor hides. */
    val workLeftToLoop: Long get() = read(Count.WorkLeft)

    /** Datagrams that arrived while a caller was inside and were copied into the connection's work. */
    val datagramsCopied: Long get() = read(Count.Copied)

    /** Datagrams that arrived after the connection stopped taking work, or found no memory to be copied into. */
    val datagramsDropped: Long get() = read(Count.Dropped)

    /** Datagrams that arrived after the connection ended: none is handed to quiche. */
    val lateDatagrams: Long get() = read(Count.Late)

    /** Times a lingering connection answered a late datagram with its CONNECTION_CLOSE again. */
    val closesResent: Long get() = read(Count.Resent)

    /**
     * Received RFC 9221 datagrams quiche's receive queue dropped, oldest first, because it was full: counted when the
     * connection finds the queue full, at every statistics read, and at its end.
     */
    val datagramsOverflowed: Long get() = read(Count.Overflowed)

    /** RFC 9221 datagrams the connection's send queue refused because it was full: the caller was told, nothing was queued. */
    val datagramsRefusedQueueFull: Long get() = read(Count.Refused)

    /** Queued RFC 9221 datagrams dropped, oldest first, to make room for a newer send. */
    val datagramsEvicted: Long get() = read(Count.Evicted)

    /** Queued RFC 9221 datagrams dropped unsent because they waited longer than the outgoing maximum age. */
    val datagramsExpiredOutgoing: Long get() = read(Count.ExpiredOut)

    /**
     * Queued RFC 9221 datagrams quiche would not take when they reached it: the path had shrunk below their size, or
     * quiche refused them with an error that ends the connection.
     */
    val datagramsDroppedUnsendable: Long get() = read(Count.Unsendable)

    /** Received RFC 9221 datagrams dropped undelivered because they waited longer than the incoming maximum age. */
    val datagramsExpiredIncoming: Long get() = read(Count.ExpiredIn)

    /** RFC 9221 datagrams dropped unsent because the connection reached its close point first: queued, at the door, or in quiche's queue. */
    val datagramsDroppedAtClose: Long get() = read(Count.DroppedAtClose)

    /**
     * Received RFC 9221 datagrams no receive had taken that were not held for the receives after the end: the
     * connection's handshake never completed, or its memory for them could not be made.
     */
    val datagramsUnheldAtEnd: Long get() = read(Count.Unheld)

    /** Received frames a receive's codec decoded inside the connection while the read was parked: on the loop in the pass that received them, or by the caller that entered the free connection to park the read. */
    val framesDecodedInside: Long get() = read(Count.OnLoop)

    /** Received frames the reading coroutine decoded itself: placed on a worker by their size, or the loop had none to serve. */
    val framesDecodedByReader: Long get() = read(Count.ByReader)

    /** Loop decodes that took longer than their codec's cost class said they would: a codec that describes itself wrongly. */
    val decodeOverruns: Long get() = read(Count.Overran)

    /** Decoders taken back from the loop after three overruns in a row: the reader's from then on, on this connection. */
    val decodersDemoted: Long get() = read(Count.Demoted)

    /** Demoted decoders a good probe gave back to the loop (a demotion expires; see DecodeDemotions). */
    val decodersRestored: Long get() = read(Count.Restored)

    /** Frames of a demoted decoder placed on the loop again to see whether it had recovered. */
    val decodeReprobes: Long get() = read(Count.Reprobed)

    /** Bytes the loop's callbacks allocated in the calls that were measured (JVM only; see [callbacksMeasured]). */
    val callbackAllocatedBytes: Long get() = read(Count.CallbackBytes)

    /** Callback calls whose allocation was measured: one in every `LoopCallbackWatch.sampleEvery`. */
    val callbacksMeasured: Long get() = read(Count.CallbackSampled)

    /** Measured callback calls that allocated more than the budget. */
    val callbackAllocationOverruns: Long get() = read(Count.CallbackOver)

    /** Datagrams whose due time quiche stamped on a clock the loop does not read: each was sent at once, unpaced. */
    val pacingClockMismatches: Long get() = read(Count.Mismatched)

    fun frameDecodedInside() = add(Count.OnLoop)

    fun frameDecodedByReader() = add(Count.ByReader)

    fun callbackMeasured(bytes: Long) {
        add(Count.CallbackSampled)
        add(Count.CallbackBytes, bytes)
    }

    fun callbackAllocationOverran() = add(Count.CallbackOver)

    /** A call was made on the loop: its running number, so one in every few is measured. Held here, not per stream, so no stream carries the count. */
    fun callbackCalled(): Long {
        add(Count.CallbackCalls)
        return read(Count.CallbackCalls)
    }

    fun decodeOverran() = add(Count.Overran)

    fun decoderDemoted() = add(Count.Demoted)

    fun decoderRestored() = add(Count.Restored)

    fun decodeReprobed() = add(Count.Reprobed)

    fun enteredInPlace() = add(Count.Entered)

    fun datagramsRefilledAfterDry() = add(Count.RefilledDry)

    fun leftForHolder() = add(Count.Busy)

    fun handedToLoop() = add(Count.Handed)

    fun serveQueued() = add(Count.ServesQueued)

    fun endLeftToLoop() = add(Count.EndsLeft)

    fun workLeftToLoop() = add(Count.WorkLeft)

    fun datagramCopied() = add(Count.Copied)

    /** A datagram was dropped without a connection answer; [why] says where, and the flight's own record names its path. */
    fun datagramDropped(why: DropReason = DropReason.CopyRefusedAtEnd) {
        add(Count.Dropped)
        if (why != DropReason.NoSocketForPath) {
            facts.leveled(why.level) { Dropped(it, why, null, null) }
        }
    }

    fun lateDatagram() {
        add(Count.Late)
        facts.debug { Dropped(it, DropReason.AfterConnectionEnded, null, null) }
    }

    fun closeResent() = add(Count.Resent)

    fun datagramsOverflowed(count: Long) {
        add(Count.Overflowed, count)
        facts.leveled(DropReason.MessagesOverflowed.level) { Dropped(it, DropReason.MessagesOverflowed, null, null) }
    }

    fun datagramRefusedQueueFull() {
        add(Count.Refused)
        facts.leveled(DropReason.MessageQueueFull.level) { Dropped(it, DropReason.MessageQueueFull, null, null) }
    }

    fun pacingClockMismatch() = add(Count.Mismatched)

    fun datagramEvicted() {
        add(Count.Evicted)
        facts.leveled(DropReason.MessageEvicted.level) { Dropped(it, DropReason.MessageEvicted, null, null) }
    }

    fun datagramExpiredOutgoing() {
        add(Count.ExpiredOut)
        facts.leveled(DropReason.MessageExpiredOutgoing.level) { Dropped(it, DropReason.MessageExpiredOutgoing, null, null) }
    }

    fun datagramDroppedUnsendable() = datagramsDroppedUnsendable(1L)

    fun datagramsDroppedUnsendable(count: Long) {
        add(Count.Unsendable, count)
        facts.leveled(DropReason.MessageUnsendable.level) { Dropped(it, DropReason.MessageUnsendable, null, null) }
    }

    fun datagramExpiredIncoming() {
        add(Count.ExpiredIn)
        facts.leveled(DropReason.MessageExpiredIncoming.level) { Dropped(it, DropReason.MessageExpiredIncoming, null, null) }
    }

    fun datagramDroppedAtClose() {
        add(Count.DroppedAtClose)
        facts.leveled(DropReason.MessagesDroppedAtClose.level) { Dropped(it, DropReason.MessagesDroppedAtClose, null, null) }
    }

    fun datagramsDroppedAtClose(count: Int) {
        add(Count.DroppedAtClose, count.toLong())
        if (count > 0) facts.leveled(DropReason.MessagesDroppedAtClose.level) { Dropped(it, DropReason.MessagesDroppedAtClose, null, null) }
    }

    fun datagramsUnheldAtEnd(count: Int) {
        add(Count.Unheld, count.toLong())
        if (count > 0) facts.leveled(DropReason.MessagesUnreadAtEnd.level) { Dropped(it, DropReason.MessagesUnreadAtEnd, null, null) }
    }

    /** Every count, read now. */
    fun seen(): CountsSeen =
        CountsSeen(
            enteredInPlace = enteredInPlace,
            leftForHolder = leftForHolder,
            handedToLoop = handedToLoop,
            datagramsCopied = datagramsCopied,
            datagramsDropped = datagramsDropped,
            lateDatagrams = lateDatagrams,
            pacingClockMismatches = pacingClockMismatches,
        )
}

/** A connection's counts as one read saw them; see [ConnCounts] for what each counts. */
internal class CountsSeen(
    val enteredInPlace: Long,
    val leftForHolder: Long,
    val handedToLoop: Long,
    val datagramsCopied: Long,
    val datagramsDropped: Long,
    val lateDatagrams: Long,
    val pacingClockMismatches: Long,
)

/** This read with the datagrams [counts] saw refused and dropped; a read that has no statistics has none. */
internal fun QuicStatsRead.withDatagramCounts(counts: ConnCounts): QuicStatsRead =
    when (this) {
        is QuicStatsRead.Read -> QuicStatsRead.Read(stats.dropping(dropsOf(counts)))
        is QuicStatsRead.Ended -> this
    }

private fun dropsOf(counts: ConnCounts) =
    QuicDatagramDrops(
        refusedQueueFull = counts.datagramsRefusedQueueFull,
        receiveQueue = counts.datagramsOverflowed,
        evicted = counts.datagramsEvicted,
        expiredOutgoing = counts.datagramsExpiredOutgoing,
        unsendable = counts.datagramsDroppedUnsendable,
        expiredIncoming = counts.datagramsExpiredIncoming,
        atClose = counts.datagramsDroppedAtClose,
    )

/** These statistics with [drops] as their datagram drops. */
private fun QuicConnectionStats.dropping(drops: QuicDatagramDrops) =
    QuicConnectionStats(
        packetsSent = packetsSent,
        packetsReceived = packetsReceived,
        packetsLost = packetsLost,
        packetsSpuriouslyLost = packetsSpuriouslyLost,
        packetsRetransmitted = packetsRetransmitted,
        bytesSent = bytesSent,
        bytesReceived = bytesReceived,
        bytesAcked = bytesAcked,
        bytesLost = bytesLost,
        streamBytesRetransmitted = streamBytesRetransmitted,
        datagramsSent = datagramsSent,
        datagramsReceived = datagramsReceived,
        paths = paths,
        activePath = activePath,
        datagramDrops = drops,
        socketDrops = socketDrops,
    )
