@file:OptIn(ExperimentalAtomicApi::class)

package com.ditchoom.trace

import com.ditchoom.file.path.FilePath
import kotlin.concurrent.atomics.AtomicInt
import kotlin.concurrent.atomics.AtomicLong
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi

/**
 * The ended connections' recordings one test keeps, within [limitBytes] in all. Past it the oldest of the ordinary ends go
 * first; the newest recording and every one that ended in an error stay. A recording is either in memory (an [EndedFlight])
 * or already in a file (a [SpilledFlight], whose file goes with it when it is dropped); the ledger holds the sizes either way.
 */
internal class FlightLedger(
    private val limitBytes: Long,
) {
    private class Entry(
        val seq: Long,
        val errored: Boolean,
        val memory: EndedFlight?,
        val file: SpilledFlight?,
        val bytes: Long,
    )

    private val lock = AtomicInt(0)
    private val ordinary = ArrayDeque<Entry>()
    private val errors = ArrayList<Entry>()
    private var total = 0L
    private var dropped = 0L
    private val full = AtomicLong(0)
    private val seqs = AtomicLong(0)
    private val spillAt = AtomicReference<FlightSpill?>(null)

    fun spillTo(spill: FlightSpill?) = spillAt.store(spill)

    fun spill(): FlightSpill? = spillAt.load()

    fun nextSeq(): Long = seqs.fetchAndAdd(1)

    /** A recording that was not accepted because the writer's queue was full. */
    fun refused() {
        full.fetchAndAdd(1).let { }
    }

    /** Keeps one ended connection's recording ([memory] or [file]) of [bytes], dropping what the limit does not leave room for. */
    fun add(
        seq: Long,
        errored: Boolean,
        memory: EndedFlight?,
        bytes: Long,
        file: SpilledFlight?,
    ) {
        val victims = ArrayList<Entry>()
        locked {
            val entry = Entry(seq, errored, memory, file, bytes)
            if (errored) errors += entry else ordinary.addLast(entry)
            total += bytes
            while (total > limitBytes) {
                val first = ordinary.firstOrNull() ?: break
                if (first === entry) break
                ordinary.removeFirst()
                total -= first.bytes
                dropped++
                victims += first
            }
        }
        val spill = spillAt.load()
        if (spill != null) for (victim in victims) victim.file?.let { spill.delete(it.path) }
    }

    /** Everything kept, oldest first, then what was dropped, when anything was. Waits for the files handed over to be written. */
    fun records(): List<KeptRecord> {
        spillAt.load()?.flush()
        val out = ArrayList<KeptRecord>()
        locked {
            val all = ArrayList<Entry>(ordinary.size + errors.size)
            all.addAll(ordinary)
            all.addAll(errors)
            all.sortBy { it.seq }
            for (entry in all) (entry.memory ?: entry.file)?.let { out += it }
            if (dropped > 0 || full.load() > 0) out += FlightsDropped(dropped, full.load(), limitBytes)
        }
        return out
    }

    /** The test passed: the files written are deleted, and what was kept is let go. */
    fun discard() {
        val spill = spillAt.load()
        val files = ArrayList<FilePath>()
        locked {
            for (entry in ordinary) entry.file?.let { files += it.path }
            for (entry in errors) entry.file?.let { files += it.path }
            ordinary.clear()
            errors.clear()
        }
        if (spill != null) {
            for (path in files) spill.delete(path)
        }
    }

    /**
     * The test passed, but what was written stays until [ParkedFlights.drop]: the files handed over are on disk when this
     * returns, and what was kept in memory is let go. Only the files of recordings written as connections ended are parked.
     */
    fun park(): ParkedFlights {
        val spill = spillAt.load()
        spill?.flush()
        val files = ArrayList<SpilledFlight>()
        locked {
            for (entry in ordinary) entry.file?.let { files += it }
            for (entry in errors) entry.file?.let { files += it }
            ordinary.clear()
            errors.clear()
        }
        files.sortBy { it.label }
        return ParkedFlights(files, spill)
    }

    private inline fun locked(body: () -> Unit) {
        while (!lock.compareAndSet(0, 1)) Unit
        try {
            body()
        } finally {
            lock.store(0)
        }
    }
}
