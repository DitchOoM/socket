@file:OptIn(ExperimentalAtomicApi::class)

package com.ditchoom.trace

import com.ditchoom.transport.trace.TraceEvent
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.time.Duration

/** Which end of a connection a flight recording was made at. */
enum class FlightSide { Client, Server }

/** What [FlightEvidence] keeps: a connection's recording, a loop's end, a loop still running or blocked, or a socket opened. */
sealed interface KeptRecord

/** One connection's flight recording as it stood when the connection ended, and the name of how it ended. */
data class EndedFlight(
    val side: FlightSide,
    val events: List<TraceEvent>,
    val end: String,
) : KeptRecord

/** Why an engine's event loop stopped. */
sealed interface LoopStop {
    /** Its owner closed it. */
    data object Closed : LoopStop

    /** A pass threw [failure], and every connection on the loop ended with it. */
    data class PassFailed(
        val failure: Throwable,
    ) : LoopStop

    /** The platform refused its thread with [failure]: it never ran a pass. */
    data class ThreadRefused(
        val failure: Throwable,
    ) : LoopStop
}

/** What an event loop counted on its thread, read when it stopped. */
data class LoopTally(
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
data class EndedLoop(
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
data class BlockedLoop(
    val loop: String,
    val connection: String,
    val code: String,
    val held: Duration,
) : KeptRecord

/**
 * A callback the event loop of [loop] ran for [connection], [code], allocated [bytes] in one call, over the [budget] it was
 * allowed: the loop's thread allocates only what application code asks of it, and this names the code.
 */
data class CallbackAllocated(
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
sealed interface Evidence {
    /** Nothing is kept: a connection's end costs this one read. */
    data object Off : Evidence

    /** Every connection that ends hands its recording on. */
    @ConsistentCopyVisibility
    data class Keeping internal constructor(
        internal val kept: KeptFlights,
    ) : Evidence
}

/** What [FlightEvidence.keep] found. */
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
object FlightEvidence {
    private val state = AtomicReference<Evidence>(Evidence.Off)

    fun current(): Evidence = state.load()

    /** Starts keeping every connection's recording and every loop's end from now on, unless they are kept already. */
    fun keep(): KeepStart =
        if (state.compareAndSet(Evidence.Off, Evidence.Keeping(KeptFlights.None))) KeepStart.Started else KeepStart.Joined

    /** What has been kept so far, oldest first, while keeping goes on. */
    fun kept(): List<KeptRecord> = oldestFirst(state.load())

    /** Stops keeping and returns what was kept, oldest first. */
    fun release(): List<KeptRecord> = oldestFirst(state.exchange(Evidence.Off))

    private fun oldestFirst(evidence: Evidence): List<KeptRecord> {
        val kept = ArrayList<KeptRecord>()
        var at =
            when (evidence) {
                is Evidence.Off -> KeptFlights.None
                is Evidence.Keeping -> evidence.kept
            }
        while (true) {
            when (at) {
                is KeptFlights.None -> return kept.asReversed()
                is KeptFlights.Then -> {
                    kept += at.record
                    at = at.before
                }
            }
        }
    }

    /** Any thread: keeps [record] while keeping is on. */
    fun add(record: KeptRecord) {
        while (true) {
            when (val seen = state.load()) {
                is Evidence.Off -> return
                is Evidence.Keeping ->
                    if (state.compareAndSet(seen, Evidence.Keeping(KeptFlights.Then(record, seen.kept)))) return
            }
        }
    }
}
