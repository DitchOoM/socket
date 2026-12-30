@file:OptIn(ExperimentalAtomicApi::class)

package com.ditchoom.trace

import com.ditchoom.file.path.FilePath
import com.ditchoom.outcome.Value
import kotlin.concurrent.atomics.AtomicLong
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.time.Duration

/** Which end of a connection a flight recording was made at. */
@InternalTraceApi
enum class FlightSide { Client, Server }

/** What [FlightEvidence] keeps: a connection's recording, a loop's end, a loop still running or blocked, or a socket opened. */
@InternalTraceApi
sealed interface KeptRecord

/** One connection's flight recording as it stood when the connection ended, and the name of how it ended. */
@InternalTraceApi
@Value
class EndedFlight(
    val side: FlightSide,
    val events: List<TraceEvent>,
    val end: String,
    /** The connection ended in an error: a recording the limit never drops. */
    val errored: Boolean = false,
) : KeptRecord

/**
 * One connection's flight recording, written to [path] when the connection ended: only this line stays in memory. [label]
 * names it in the bundle, [end] how the connection ended, [bytes] its size.
 */
@InternalTraceApi
@Value
class SpilledFlight(
    val side: FlightSide,
    val end: String,
    val errored: Boolean,
    val path: FilePath,
    val label: String,
    val bytes: Long,
) : KeptRecord

/**
 * The recordings of ended connections the test did not keep: [count] were dropped, oldest of the ordinary ends first,
 * because the kept ones passed [limitBytes], and [refused] were not written because the writer's queue was full.
 */
@InternalTraceApi
@Value
class FlightsDropped(
    val count: Long,
    val refused: Long,
    val limitBytes: Long,
) : KeptRecord

/**
 * Where an ended connection's recording is written as it ends, on platforms with files. [write] and [delete] may be called
 * from any thread, a connection's loop included, and must not block it on file I/O; [flush] returns once everything handed
 * over so far is on disk (or deleted).
 */
@InternalTraceApi
interface FlightSpill {
    /** Hands [text], the recording numbered [seq], to be written. Answers where, or that it was not accepted. */
    fun write(
        seq: Long,
        side: FlightSide,
        text: String,
        errored: Boolean,
    ): SpillWrite

    /** Removes the file at [path], after any write of it already handed over. */
    fun delete(path: FilePath)

    /** Returns once what was handed over is written or deleted. */
    fun flush()
}

/** What [FlightSpill.write] did. */
@InternalTraceApi
sealed interface SpillWrite {
    /** Accepted: the file will be at [path], named [label] in the bundle. */
    @Value
    class Queued(
        val path: FilePath,
        val label: String,
    ) : SpillWrite

    /** Not accepted: the writer's queue is full. */
    data object Refused : SpillWrite
}

/**
 * The files a passed test's connections were written to, kept past its end ([FlightEvidence.park]). [files] are on disk until
 * [drop] deletes them; [drop] is safe to call more than once.
 */
@InternalTraceApi
class ParkedFlights internal constructor(
    val files: List<SpilledFlight>,
    private val spill: FlightSpill?,
) {
    /** Deletes the files. */
    fun drop() {
        val at = spill ?: return
        for (file in files) at.delete(file.path)
    }
}

/** Why an engine's event loop stopped. */
@InternalTraceApi
sealed interface LoopStop {
    /** Its owner closed it. */
    data object Closed : LoopStop

    /** A pass threw [failure], and every connection on the loop ended with it. */
    @Value
    class PassFailed(
        val failure: Throwable,
    ) : LoopStop

    /** The platform refused its thread with [failure]: it never ran a pass. */
    @Value
    class ThreadRefused(
        val failure: Throwable,
    ) : LoopStop
}

/** What an event loop counted on its thread, read when it stopped. */
@InternalTraceApi
@Value
class LoopTally(
    val passes: Long,
    val waits: Long,
    val datagramsIn: Long,
    val datagramsOut: Long,
    /** Sends the socket refused, each a send that left datagrams in the batch or dropped one. */
    val sendRefusals: Long,
    /** Receives the socket refused with an error. */
    val receiveFailures: Long,
    /** Datagrams larger than a receive slot: dropped, never handed to quiche. */
    val datagramsTruncated: Long,
    val lanesCut: Long,
    /** Nanoseconds from the loop's making to its thread's first pass: a loop whose thread started late shows it here. */
    val startedAfterNanos: Long = 0L,
    /** Nanoseconds of the loop's longest single pass: a pass that blocked shows it here. */
    val longestPassNanos: Long = 0L,
)

/**
 * The event loop named [name] stopped, for [end], having counted [tally]; [events] is its own flight recording: each
 * wait's wake, and each datagram it handed its sockets and how they answered.
 */
@InternalTraceApi
@Value
class EndedLoop(
    val name: String,
    val end: LoopStop,
    val tally: LoopTally,
    val events: List<TraceEvent>,
) : KeptRecord

/**
 * Application code held the thread of the event loop named [loop] for [held] without pausing, so no connection on that
 * loop was served meanwhile: [code], a stream's handler or another block, of [connection]. Kept once for each such step,
 * while it still runs or as it returns.
 */
@InternalTraceApi
@Value
class BlockedLoop(
    val loop: String,
    val connection: String,
    val code: String,
    val held: Duration,
) : KeptRecord

/**
 * A callback the event loop of [loop] ran for [connection], [code], allocated [bytes] in one call, over the [budget] it was
 * allowed: the loop's thread allocates only what application code asks of it, and this names the code.
 */
@InternalTraceApi
@Value
class CallbackAllocated(
    val loop: String,
    val connection: String,
    val code: String,
    val bytes: Long,
    val budget: Long,
) : KeptRecord

/** The records kept so far, newest first. */
internal sealed interface KeptFlights {
    data object None : KeptFlights

    class Then(
        val record: KeptRecord,
        val before: KeptFlights,
    ) : KeptFlights
}

/** Whether connections that end hand their flight recording on. */
@InternalTraceApi
sealed interface Evidence {
    /** Nothing is kept: a connection's end costs this one read. */
    data object Off : Evidence

    /** Every connection that ends hands its recording on. */
    @Value
    class Keeping internal constructor(
        internal val kept: KeptFlights,
        internal val ledger: FlightLedger,
    ) : Evidence
}

/** What [FlightEvidence.keep] found. */
@InternalTraceApi
sealed interface KeepStart {
    /** Nothing was being kept: this caller started it and releases it. */
    data object Started : KeepStart

    /** Recordings were already being kept for another holder, which releases them. */
    data object Joined : KeepStart
}

/**
 * Where the flight recordings of ended connections, and the ends of stopped event loops, are kept while a test runs, so
 * a failed test can write what every connection it touched saw and why any loop stopped. Off unless [keep] was called;
 * a QUIC engine hands each ending connection's recording, and each stopped loop's end, to [add].
 */
@InternalTraceApi
object FlightEvidence {
    private val state = AtomicReference<Evidence>(Evidence.Off)

    /** The most text, in bytes, the ended connections' recordings of one test keep; the oldest ordinary ones go first. */
    private val limit = AtomicLong(DEFAULT_LIMIT_BYTES)

    fun current(): Evidence = state.load()

    /** Sets the limit on the total size of the recordings kept for the test that starts next. */
    fun limitBytes(bytes: Long) = limit.store(bytes)

    /**
     * Starts keeping every connection's recording and every loop's end from now on, unless they are kept already.
     *
     * This holds for connections opened after the call: a connection that was already open may keep a shorter record of its
     * datagrams, so that a later release may shorten recordings nobody can read.
     */
    fun keep(): KeepStart =
        if (state.compareAndSet(Evidence.Off, Evidence.Keeping(KeptFlights.None, FlightLedger(limit.load())))) {
            KeepStart.Started
        } else {
            KeepStart.Joined
        }

    /** Recordings kept from now on are written through [spill] as the connections end, while keeping goes on. */
    fun spillTo(spill: FlightSpill?) {
        (state.load() as? Evidence.Keeping)?.ledger?.spillTo(spill)
    }

    /** What has been kept so far, oldest first, while keeping goes on. */
    fun kept(): List<KeptRecord> = oldestFirst(state.load())

    /** Stops keeping and returns what was kept, oldest first. Files already written stay. */
    fun release(): List<KeptRecord> = oldestFirst(state.exchange(Evidence.Off))

    /** Stops keeping and deletes the files that were written: the test passed. */
    fun discard() {
        (state.exchange(Evidence.Off) as? Evidence.Keeping)?.ledger?.discard()
    }

    /**
     * Stops keeping like [discard], but the files already written stay, on disk and in the answer, until [ParkedFlights.drop]:
     * for a test that passed whose connections may still be named after it, by a check that settles later. Nothing is held in
     * memory but the file names, at most the limit's worth of files.
     */
    fun park(): ParkedFlights = (state.exchange(Evidence.Off) as? Evidence.Keeping)?.ledger?.park() ?: ParkedFlights(emptyList(), null)

    private fun oldestFirst(evidence: Evidence): List<KeptRecord> {
        val kept = ArrayList<KeptRecord>()
        var at =
            when (evidence) {
                is Evidence.Off -> KeptFlights.None
                is Evidence.Keeping -> evidence.kept
            }
        while (true) {
            when (at) {
                is KeptFlights.None -> break
                is KeptFlights.Then -> {
                    kept += at.record
                    at = at.before
                }
            }
        }
        kept.reverse()
        if (evidence is Evidence.Keeping) kept += evidence.ledger.records()
        return kept
    }

    /** Any thread: keeps [record] while keeping is on. */
    fun add(record: KeptRecord) {
        while (true) {
            when (val seen = state.load()) {
                is Evidence.Off -> return
                is Evidence.Keeping ->
                    if (record is EndedFlight) {
                        seen.ledger.add(seen.ledger.nextSeq(), record.errored, record, estimate(record.events), null)
                        return
                    } else if (state.compareAndSet(seen, Evidence.Keeping(KeptFlights.Then(record, seen.kept), seen.ledger))) {
                        return
                    }
            }
        }
    }

    /**
     * Any thread, the connection's loop's included: a connection ended [end] at [side] and [record] writes its whole recording
     * into the sink it is given. Where a [FlightSpill] is set the recording is turned to text there and then and handed to it,
     * so no event outlives this call; otherwise the events are kept in memory. Either way the kept recordings stay within the
     * limit: the oldest ordinary ones are dropped first, the newest and any that [errored] never.
     */
    fun addEnded(
        side: FlightSide,
        end: String,
        errored: Boolean,
        record: (TraceSink) -> Unit,
    ) {
        val seen = state.load() as? Evidence.Keeping ?: return
        val ledger = seen.ledger
        val spill = ledger.spill()
        if (spill == null) {
            val events = ArrayList<TraceEvent>()
            record { events += it }
            ledger.add(ledger.nextSeq(), errored, EndedFlight(side, events, end, errored), estimate(events), null)
            return
        }
        val text = StringBuilder()
        record {
            text.append(it.toString()).append('\n')
        }
        val seq = ledger.nextSeq()
        when (val written = spill.write(seq, side, text.toString(), errored)) {
            is SpillWrite.Queued ->
                ledger.add(
                    seq,
                    errored,
                    null,
                    text.length.toLong(),
                    SpilledFlight(side, end, errored, written.path, written.label, text.length.toLong()),
                )
            is SpillWrite.Refused -> ledger.refused()
        }
    }

    /** The size, in characters of the text a trace file would hold, of [events]. */
    private fun estimate(events: List<TraceEvent>): Long {
        var size = 0L
        for (event in events) size += event.toString().length + 1
        return size
    }

    const val DEFAULT_LIMIT_BYTES: Long = 32L * 1024 * 1024
}
