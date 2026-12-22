@file:OptIn(ExperimentalAtomicApi::class)

package com.ditchoom.quic.quiche.core.observe

import com.ditchoom.io.loop.Queue
import kotlin.concurrent.atomics.AtomicInt
import kotlin.concurrent.atomics.AtomicLong
import kotlin.concurrent.atomics.AtomicLongArray
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi

/**
 * A connection's operation trail: the last [capacity] stages of the operations its callers handed it, each one record
 * of primitive words in a preallocated ring, so recording allocates nothing and takes no lock. Any thread writes, as
 * stages happen on the caller's thread, inside the connection and on a cancelling thread; [FlightRing] is the
 * connection's own and records what crossed its edges. A record is [FlightRing]'s layout:
 *
 * ```
 * w0  nanos on the connection's loop clock
 * w1  stage(8) | operation kind(8) | operation id(32) | detail(16)
 * w2  stream id, or 0 for an operation of the connection
 * w3  the stage's value: a park's bound in nanos, a completion's bytes or stream, a wake's [Landed]
 * ```
 *
 * A writer claims a sequence number, writes the slot it maps to, and publishes the slot by storing the number last. A
 * reader reads in claim order and stops at the first record claimed and not yet published, so it never shows a stage
 * without the stages claimed before it, and its next read starts there; a record the ring overwrote is skipped, never
 * misread. The oldest record is overwritten when the ring is full.
 *
 * The words are made by the first stage recorded, in one piece of [capacity] records: a connection that records nothing
 * holds none, and the ring is never grown (a lock-free array is not resized in place). [capacity] is chosen when the
 * trail is made: see [FlightSize].
 */
@Queue
internal class OpTrail(
    val capacity: Int,
) {
    private sealed interface Made {
        data object Not : Made

        class Yes(
            val words: AtomicLongArray,
        ) : Made
    }

    private val made = AtomicReference<Made>(Made.Not)

    /** The ring's words: made by the first caller (a lost race drops its own), then the same array for all. */
    private fun words(): AtomicLongArray {
        when (val seen = made.load()) {
            is Made.Yes -> return seen.words
            Made.Not -> {
                made.compareAndSet(seen, Made.Yes(AtomicLongArray(capacity * WORDS)))
                return (made.load() as Made.Yes).words
            }
        }
    }

    /** Whether any stage has been recorded: the ring is made. */
    private fun ringOrNull(): AtomicLongArray? = (made.load() as? Made.Yes)?.words

    private val claimed = AtomicLong(0L)
    private val ids = AtomicInt(0)

    /** The connection's next operation id. */
    fun id(): OpId = OpId(ids.fetchAndAdd(1))

    /** A new operation of [kind], with the connection's next id. */
    fun mark(kind: OpKind): OpMark = id().of(kind)

    /** Claims the next record, to [put] once its stage is known; records claimed after it are ordered after it. */
    fun claim(): Long = claimed.fetchAndAdd(1L)

    /** Writes record [n], claimed by [claim], and publishes it. */
    fun put(
        n: Long,
        nanos: Long,
        stage: FlightKind,
        mark: OpMark,
        detail: Int,
        stream: Long,
        value: Long,
    ) {
        if (capacity == 0) return
        val words = words()
        val at = (n % capacity).toInt() * WORDS
        words.storeAt(at, UNPUBLISHED)
        words.storeAt(at + 1, nanos)
        words.storeAt(at + 2, pack(stage, mark, detail))
        words.storeAt(at + 3, stream)
        words.storeAt(at + 4, value)
        words.storeAt(at, n + 1)
    }

    /** Records how far the ring was claimed: records from here on come after every record read before. */
    fun written(): Long = claimed.load()

    /**
     * Adds to [into] the published records from [from] (a sequence number) up to [written], oldest first, stopping at the
     * first one claimed and not yet published; returns the number read up to, where the next read starts. Records the
     * ring overwrote are skipped. Off the hot path: it allocates.
     */
    fun read(
        from: Long,
        into: MutableList<OpRecord>,
    ): Long {
        val until = written()
        // Nothing recorded yet: no record is published, so the next read starts where this one would have.
        val words = ringOrNull() ?: return maxOf(from, until - capacity, 0L)
        for (n in maxOf(from, until - capacity, 0L) until until) {
            val at = (n % capacity).toInt() * WORDS
            val held = words.loadAt(at)
            // Below n + 1 the slot still holds an older lap, or is being written: record n is not published yet.
            if (held < n + 1) return n
            if (held != n + 1) continue
            val nanos = words.loadAt(at + 1)
            val packed = words.loadAt(at + 2)
            val stream = words.loadAt(at + 3)
            val value = words.loadAt(at + 4)
            if (words.loadAt(at) != n + 1) continue
            val detail = (packed ushr DETAIL_SHIFT).toInt() and DETAIL_MASK
            val stage =
                when (FlightKind.entries[(packed ushr STAGE_SHIFT).toInt() and BYTE]) {
                    FlightKind.OpSubmit -> OpStage.Submitted(OpPlace.entries[detail])
                    FlightKind.OpPark -> OpStage.Parked(value)
                    FlightKind.OpWake -> OpStage.Woken(OpThread.entries[detail], Landed.entries[value.toInt()])
                    FlightKind.OpResume -> OpStage.Resumed(OpThread.entries[detail])
                    FlightKind.OpComplete -> OpStage.Completed(OpOutcome.entries[detail], value)
                    FlightKind.OpEnd -> OpStage.Ended(OpEndWhy.entries[detail])
                    FlightKind.HandlerHeld -> OpStage.Held(StreamSide.entries[detail], value)
                    FlightKind.HandlerMoved -> OpStage.Moved(StreamSide.entries[detail and 1], MoveWhy.of(detail ushr 1, value))
                    // Only operation stages are put here.
                    FlightKind.DatagramIn, FlightKind.DatagramOut, FlightKind.TimerArm, FlightKind.TimerFire,
                    FlightKind.NetworkEvent, FlightKind.QuichePathEvent, FlightKind.ConnEnd, FlightKind.DatagramDropped,
                    FlightKind.PacingClockMismatch, FlightKind.HandOff, FlightKind.SendGate, FlightKind.Wake,
                    FlightKind.StreamWrite, FlightKind.CloseAsked, FlightKind.PassEnded, FlightKind.IdIssued,
                    FlightKind.CloseOwed, FlightKind.CloseOwedSplit, FlightKind.CloseAcks, FlightKind.CloseAcksCounts,
                    -> continue
                }
            into += OpRecord(nanos, OpMark(packed and OP_MASK), stream, stage)
        }
        return until
    }

    private fun pack(
        stage: FlightKind,
        mark: OpMark,
        detail: Int,
    ): Long =
        (stage.ordinal.toLong() shl STAGE_SHIFT) or (mark.word and OP_MASK) or ((detail.toLong() and DETAIL_MASK.toLong()) shl DETAIL_SHIFT)

    internal companion object {
        private const val WORDS = 5
        private const val UNPUBLISHED = 0L
        private const val STAGE_SHIFT = 56
        private const val DETAIL_SHIFT = 40
        private const val DETAIL_MASK = 0xFFFF
        private const val BYTE = 0xFF

        /** The kind (8 bits) and id (32 bits) of an [OpMark]. */
        private const val OP_MASK = 0xFF_FFFF_FFFFL
    }
}
