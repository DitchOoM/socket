@file:OptIn(ExperimentalAtomicApi::class, com.ditchoom.transport.InternalSocketApi::class)

package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.freeIfNeeded
import com.ditchoom.io.decode.threadAllocatedBytes
import com.ditchoom.io.decode.threadAllocationMeasured
import com.ditchoom.io.loop.Queue
import com.ditchoom.io.loop.reportOnThisThread
import com.ditchoom.quic.AbortWhy
import com.ditchoom.quic.QuicCloseCircumstance
import com.ditchoom.quic.QuicStreamId
import com.ditchoom.quic.QuicStreamReceiver
import com.ditchoom.quic.ReceiverPlace
import com.ditchoom.quic.ScopedRead
import com.ditchoom.quic.asEnd
import com.ditchoom.quic.quiche.core.conn.ConnWork
import com.ditchoom.quic.quiche.core.conn.Inside
import com.ditchoom.quic.quiche.core.life.ConnEnd
import com.ditchoom.quic.quiche.core.observe.deliveredOnLane
import com.ditchoom.quic.quiche.core.sched.HandlerSite
import com.ditchoom.quic.quiche.core.sched.QueuedOnce
import com.ditchoom.quic.quiche.core.stream.Retry
import com.ditchoom.quic.quiche.core.stream.Side
import com.ditchoom.quic.quiche.core.stream.StreamTable
import com.ditchoom.quic.quiche.core.stream.Waiter
import com.ditchoom.quic.quiche.core.udp.NativeBytes
import com.ditchoom.trace.BlockedLoop
import com.ditchoom.trace.CallbackAllocated
import com.ditchoom.trace.Evidence
import com.ditchoom.trace.FlightEvidence
import com.ditchoom.trace.LoopCallbackWatch
import com.ditchoom.transport.BufferSeat
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Runnable
import kotlin.concurrent.atomics.AtomicInt
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.time.Duration.Companion.nanoseconds

/**
 * Hands a stream's bytes to its [receiver] on the connection's handler [lane]: the loop reads everything quiche holds
 * for the stream into one buffer the stream keeps ([LENT_ROOM] bytes, or all the reads before kept), hands it to the
 * lane, and reads nothing more until the receiver returned. So a receiver slow to return keeps the stream's
 * flow-control window shut, and the bytes held for it are bounded by the window and this buffer. The lane gives the
 * stream back to the loop after each call.
 *
 * A receiver takes what it can, as the buffer's position says; the rest stays in the buffer and is offered again,
 * first in the next call: at once when the receiver took some, else with the next bytes that arrive or once the
 * stream's own send queue makes room (a reply the queue could not take). Until the held bytes are taken, the buffer's
 * room is what the loop reads into, so a receiver that takes nothing holds the peer back.
 *
 * A stream read before starts with what those reads kept, copied once into the buffer, and with the end they met.
 *
 * The loop owns the buffer while no delivery is out, the lane while one is; the hand-offs between them order the two.
 */
@Queue
internal class StreamInbox(
    private val connection: InboxHost,
    private val stream: QuicStreamId,
    private val lane: CoroutineDispatcher,
    private val receiver: QuicStreamReceiver,
    private val failedCode: com.ditchoom.quic.QuicAppErrorCode,
    before: InboxBefore = InboxBefore.Nothing,
) : ConnWork(),
    Waiter,
    RoomListener {
    private var lent = connection.bufferFactory.allocate(LENT_ROOM.bytes)
    private var address = addressOf(lent)

    /** How many bytes [lent] holds: [LENT_ROOM], or more when the reads before kept more. */
    private var room = LENT_ROOM
    private val out = AtomicInt(IDLE)

    private val pace = AtomicReference(InboxPace.Moving)

    /** Written by the loop before a delivery goes to the lane, and by the lane in it; the hand-offs order the two. */
    private var start = 0
    private var held = 0
    private var length = 0
    private var ending: InboxEnding = InboxEnding.Not

    /** Inside only: the reads whose kept bytes this has yet to take. */
    private var before = before
    private val deliver = Runnable { deliverOnLane() }

    /** The read-again work, queued at most once: the lane hands it after each call and the loop when send room is made. */
    private val again = QueuedOnce<ConnWork>(Again())

    override fun run(inside: Inside) {
        takeOver(inside.streams)
        when (ending) {
            // The reads before met the stream's end: what they kept and the end are delivered, and quiche has no more.
            is InboxEnding.With -> {
                drain(inside.streams)
                return
            }
            is InboxEnding.Not -> Unit
        }
        val entry = inside.streams.entry(stream)
        when (drain(inside.streams)) {
            Retry.Again -> entry.parkReader(this)
            Retry.Settled -> inside.streams.collect(entry)
        }
    }

    override fun retry(table: StreamTable): Retry = drain(table)

    /** Takes what the reads before kept, and the end they met: the first call's bytes, and the end after them. */
    private fun takeOver(table: StreamTable) {
        val reads =
            when (val now = before) {
                is InboxBefore.Reads -> now.inbox
                is InboxBefore.Nothing -> return
            }
        before = InboxBefore.Nothing
        val kept = reads.keptCount()
        if (kept > room) {
            // A receive grew the reads' buffer for a frame and left part of it: this one holds all it kept.
            val bigger = connection.bufferFactory.allocate(kept.bytes)
            val at = addressOf(bigger)
            BufferSeat.grew(connection.bufferFactory, room.bytes, kept.bytes)
            lent.freeNativeMemory()
            lent = bigger
            address = at
            room = kept
        }
        lent.setLimit(room)
        lent.position(0)
        held = reads.passTo(lent)
        table.unpark(stream, reads)
        when (val met = reads.endMet()) {
            is ReadEnd.Open -> Unit
            is ReadEnd.Ended ->
                ending =
                    when (val answer = met.answer) {
                        is ReadNext.Ended -> InboxEnding.With(answer.end)
                        is ReadNext.Lent, is ReadNext.Held, is ReadNext.Unmet, is ReadNext.DeadlinePassed, is ReadNext.Closed,
                        is ReadNext.Busy, is ReadNext.Refused, is ReadNext.Cancelled,
                        -> InboxEnding.With(ScopedRead.End.ConnectionEnded(publicEndOf(ConnEnd.Released)))
                    }
        }
    }

    /** Reads what quiche holds after the held bytes and hands both to the lane, unless a delivery is still out. */
    private fun drain(table: StreamTable): Retry {
        if (out.load() == OUT) return Retry.Again
        if (start > 0 && start + held > room - room / 4) compact()
        var end = start + held
        while (ending is InboxEnding.Not && room - end > 0) {
            val read =
                table.io.recv(stream, address + end, room - end).fold(
                    more = { it },
                    last = { read ->
                        table.entry(stream).finished()
                        ending = InboxEnding.With(ScopedRead.End.PeerFinished)
                        read
                    },
                    nothingYet = { 0 },
                    gone = {
                        ending = InboxEnding.With(ScopedRead.End.ConnectionEnded(publicEndOf(ConnEnd.Released)))
                        0
                    },
                    reset = { code ->
                        table.entry(stream).receiveEnded(Side.Reset(code))
                        ending = InboxEnding.With(ScopedRead.End.PeerReset(code))
                        0
                    },
                    error = {
                        // quiche refused the read of an open stream: nothing more comes on it.
                        ending = InboxEnding.With(ScopedRead.End.ConnectionEnded(publicEndOf(ConnEnd.Released)))
                        0
                    },
                )
            end += read
            if (read == 0) break
        }
        val fresh = end - start - held
        length = held + fresh
        val ended = ending !is InboxEnding.Not
        val moving = pace.load() == InboxPace.Moving
        if (fresh > 0 || (ended && held == 0) || (moving && (held > 0 || ended))) {
            out.store(OUT)
            if (length > 0 && runsOnLoop()) deliverOnLoop() else lane.dispatch(HandlerSite.Unnamed, deliver)
        }
        return if (ended) Retry.Settled else Retry.Again
    }

    /** Whether the receiver asks, with the bytes in view, to be called here on the loop in this pass. */
    private fun runsOnLoop(): Boolean {
        lent.setLimit(start + length)
        lent.position(start)
        return userCode(failed = { false }) { receiver.placeFor(lent) == ReceiverPlace.Loop }
    }

    /**
     * The receiver's call, made in the pass that read the bytes, timed against the loop's turn: a call that held the loop
     * longer is kept as the flight evidence of a blocked loop. What the receiver throws gives the stream up, as on the lane,
     * and is reported on this thread's uncaught handler.
     */
    private fun deliverOnLoop() {
        val clock = connection.clocks.monotonic
        val measure = threadAllocationMeasured && connection.counts.callbackCalled() % LoopCallbackWatch.sampleEvery() == 0L
        val began = clock.now().raw
        val allocatedBefore = if (measure) threadAllocatedBytes() else 0L
        userCode(failed = { thrown -> reportOnThisThread(thrown) }) { deliverOnLane() }
        val allocated = if (measure) threadAllocatedBytes() - allocatedBefore else 0L
        val took = clock.now().raw - began
        if (measure) allocationOf(allocated)
        if (took > connection.decodePolicy.turnBudgetNanos) {
            val session = connection.overranOnLoop()
            when (FlightEvidence.current()) {
                is Evidence.Off -> Unit
                is Evidence.Keeping ->
                    FlightEvidence.add(
                        BlockedLoop("the loop of the connection", session, "the receiver of stream ${stream.id}", took.nanoseconds),
                    )
            }
        }
    }

    /** A measured call allocated [bytes]: counted, and kept as the flight evidence of a callback over its budget. */
    private fun allocationOf(bytes: Long) {
        connection.counts.callbackMeasured(bytes)
        val budget = LoopCallbackWatch.budgetBytes()
        if (bytes <= budget) return
        connection.counts.callbackAllocationOverran()
        when (FlightEvidence.current()) {
            is Evidence.Off -> Unit
            is Evidence.Keeping ->
                FlightEvidence.add(
                    CallbackAllocated(
                        "the loop of the connection",
                        connection.overranSession(),
                        "the receiver of stream ${stream.id}",
                        bytes,
                        budget,
                    ),
                )
        }
    }

    /** Moves the held bytes to the buffer's start, so the room after them is whole again. */
    private fun compact() {
        lent.setLimit(room)
        for (i in 0 until held) {
            val b = lent.get(start + i)
            lent.position(i)
            lent.writeByte(b)
        }
        start = 0
    }

    override fun connectionEnded(end: ConnEnd) {
        // What the reads before kept is not delivered after the connection's end: their buffer goes back.
        when (val now = before) {
            is InboxBefore.Reads -> now.inbox.dropPassed()
            is InboxBefore.Nothing -> Unit
        }
        before = InboxBefore.Nothing
        if (out.load() == OUT) return
        start = 0
        held = 0
        length = 0
        ending = InboxEnding.With(ScopedRead.End.ConnectionEnded(publicEndOf(end)))
        out.store(OUT)
        lane.dispatch(HandlerSite.Unnamed, deliver)
    }

    override fun gone(end: ConnEnd) = connectionEnded(end)

    // ---- the lane ----

    /**
     * Hands the receiver what the loop read after what it held, keeps what the receiver left, then the end once nothing
     * is held, else gives the stream back to the loop.
     */
    private fun deliverOnLane() {
        if (length > 0) {
            lent.setLimit(start + length)
            lent.position(start)
            pace.store(InboxPace.InCall)
            var returned = InboxReturned.No
            try {
                receiver.onBytes(lent)
                returned = InboxReturned.Yes
            } finally {
                when (returned) {
                    InboxReturned.Yes -> Unit
                    InboxReturned.No -> {
                        // A receiver that throws gives the stream up: the peer is told to stop, and nothing more is called.
                        connection.stopReading(stream, failedCode, AbortWhy.ReceiverThrew)
                        letGo()
                    }
                }
            }
            val taken = (lent.position() - start).coerceIn(0, length)
            connection.counts.facts.deliveredOnLane(stream.id, taken, false)
            held = length - taken
            start = if (held == 0) 0 else start + taken
            // Room made during a call that took nothing turned InCall into RoomInCall: the held bytes move.
            if (taken > 0 || held == 0 || !pace.compareAndSet(InboxPace.InCall, InboxPace.Stalled)) pace.store(InboxPace.Moving)
        }
        when (val now = ending) {
            is InboxEnding.With ->
                if (held == 0) {
                    if (now.end == ScopedRead.End.PeerFinished) connection.counts.facts.deliveredOnLane(stream.id, 0, true)
                    receiver.onEnd(now.end.asEnd())
                    return letGo()
                }
            is InboxEnding.Not -> Unit
        }
        out.store(IDLE)
        // A receiver that took none waits for new bytes, which wake the parked reader, or for send room ([roomMade]).
        if (pace.load() == InboxPace.Moving) again.hand(connection::handToLoop)
    }

    /**
     * The stream's send queue made room: held bytes a stalled receiver could not reply to are offered again, and room
     * made while a call is out is kept, so a call that then takes nothing does not wait for room already made.
     */
    fun roomMade() {
        while (true) {
            when (val now = pace.load()) {
                InboxPace.Stalled -> if (pace.compareAndSet(now, InboxPace.Moving)) return again.hand(connection::handToLoop)
                InboxPace.InCall -> if (pace.compareAndSet(now, InboxPace.RoomInCall)) return
                InboxPace.Moving, InboxPace.RoomInCall -> return
            }
        }
    }

    private fun letGo() {
        lent.freeIfNeeded()
        connection.receiverLeft()
    }

    /** Back inside after a delivery: reads what quiche held meanwhile, since no new datagram may come to wake the reader. */
    private inner class Again : ConnWork() {
        override fun run(inside: Inside) {
            again.running()
            if (drain(inside.streams) == Retry.Settled) inside.streams.unpark(stream, this@StreamInbox)
        }

        /** The connection ended with no delivery out: the receiver hears the end now, on the lane that handed this. */
        override fun gone(end: ConnEnd) {
            receiver.onEnd(publicEndOf(end).asEnd())
            letGo()
        }
    }

    private fun addressOf(buffer: PlatformBuffer): Long =
        NativeBytes.addressing(
            buffer,
            { it },
            {
                buffer.freeNativeMemory()
                raise(Raised.FactoryNotNative(buffer), QuicCloseCircumstance.Ended)
            },
        )

    private companion object {
        const val IDLE = 0
        const val OUT = 1

        /** The stream's receive buffer: what one call is lent at most. */
        const val LENT_ROOM = 65_536
    }
}
