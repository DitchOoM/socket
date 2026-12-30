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
 * A writer claims a sequence number, takes the slot it maps to, writes it and publishes it: the slot's first word holds the
 * number and how far its record is ([State]). A slot has one writer at a time: one that was held up until the ring came round to
 * its slot again finds the newer number there and drops its record, and a newer record that finds an older writer still at it is
 * dropped too and leaves its number. A reader reads in claim order and stops at the first record claimed and not yet
 * published, so it never shows a stage without the stages claimed before it, and its next read starts there; a record the
 * ring overwrote or dropped is skipped, never misread. The oldest record is overwritten when the ring is full.
 *
 * The words are made by the first stage recorded, in one piece of [capacity] records: a connection that records nothing
 * holds none, and the ring is never grown (a lock-free array is not resized in place). [capacity] is chosen when the
 * trail is made: see [FlightSize][com.ditchoom.quic.quiche.core.conn.FlightSize].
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

    /** The ring's words: made by the first caller (a lost race drops its own array), then the same array for all. */
    private fun words(): AtomicLongArray {
        while (true) {
            when (val seen = made.load()) {
                is Made.Yes -> return seen.words
                is Made.Not -> made.compareAndSet(seen, Made.Yes(AtomicLongArray(capacity * WORDS))).let { }
            }
        }
    }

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
        if (!takes(words, at, n + 1)) return
        words.storeAt(at + 1, nanos)
        words.storeAt(at + 2, pack(stage, mark, detail))
        words.storeAt(at + 3, stream)
        words.storeAt(at + 4, value)
        published(words, at, n + 1)
    }

    /** Whether the slot at [at] is record [number]'s to write. */
    private fun takes(
        words: AtomicLongArray,
        at: Int,
        number: Long,
    ): Boolean {
        while (true) {
            val now = words.loadAt(at)
            if (numberOf(now) >= number) return false
            if (stateOf(now) and State.WRITING != 0L) {
                // An older writer is still there.
                if (words.compareAndSetAt(at, now, slot(number, State.LAPPED))) return false
            } else if (words.compareAndSetAt(at, now, slot(number, State.WRITING))) {
                return true
            }
        }
    }

    /** Record [number] is written: published, unless a newer one was dropped for it meanwhile. */
    private fun published(
        words: AtomicLongArray,
        at: Int,
        number: Long,
    ) {
        if (words.compareAndSetAt(at, slot(number, State.WRITING), slot(number, State.PUBLISHED))) return
        while (true) {
            val now = words.loadAt(at)
            if (words.compareAndSetAt(at, now, slot(numberOf(now), State.FREE))) return
        }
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
        val ring = made.load()
        if (ring !is Made.Yes) return maxOf(from, until - capacity, 0L)
        val words = ring.words
        for (n in maxOf(from, until - capacity, 0L) until until) {
            val at = (n % capacity).toInt() * WORDS
            val held = words.loadAt(at)
            // Below n + 1 the slot still holds an older lap: record n is not published yet, as one that is being written.
            if (numberOf(held) < n + 1 || held == slot(n + 1, State.WRITING)) return n
            if (held != slot(n + 1, State.PUBLISHED)) continue
            val nanos = words.loadAt(at + 1)
            val packed = words.loadAt(at + 2)
            val stream = words.loadAt(at + 3)
            val value = words.loadAt(at + 4)
            if (words.loadAt(at) != held) continue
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
                    FlightKind.DriverCall,
                    -> continue
                }
            into += OpRecord(nanos, OpMark(packed and OP_MASK), stream, stage)
        }
        return until
    }

    /** How far the record of a slot is, in the two low bits of its first word. */
    private object State {
        /** Nothing to read: none was there, or it was dropped. */
        const val FREE = 0L
        const val PUBLISHED = 1L
        const val WRITING = 2L

        /** Dropped, with an older record's writer still at the slot: it has the bit of [WRITING] too. */
        const val LAPPED = 3L
    }

    private fun slot(
        number: Long,
        state: Long,
    ): Long = (number shl STATE_BITS) or state

    private fun numberOf(slot: Long): Long = slot ushr STATE_BITS

    private fun stateOf(slot: Long): Long = slot and STATE_MASK

    private fun pack(
        stage: FlightKind,
        mark: OpMark,
        detail: Int,
    ): Long =
        (stage.ordinal.toLong() shl STAGE_SHIFT) or (mark.word and OP_MASK) or ((detail.toLong() and DETAIL_MASK.toLong()) shl DETAIL_SHIFT)

    internal companion object {
        private const val WORDS = 5
        private const val STATE_BITS = 2
        private const val STATE_MASK = 3L
        private const val STAGE_SHIFT = 56
        private const val DETAIL_SHIFT = 40
        private const val DETAIL_MASK = 0xFFFF
        private const val BYTE = 0xFF

        /** The kind (8 bits) and id (32 bits) of an [OpMark]. */
        private const val OP_MASK = 0xFF_FFFF_FFFFL
    }
}
