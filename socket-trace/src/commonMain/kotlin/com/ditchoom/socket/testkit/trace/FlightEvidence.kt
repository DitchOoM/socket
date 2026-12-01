@file:OptIn(ExperimentalAtomicApi::class)

package com.ditchoom.socket.testkit.trace

import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi

/** Which end of a connection a flight recording was made at. */
enum class FlightSide { Client, Server }

/** One connection's flight recording as it stood when the connection ended, and the name of how it ended. */
class EndedFlight(
    val side: FlightSide,
    val events: List<TraceEvent>,
    val end: String,
)

/** The recordings kept so far, newest first. */
internal sealed interface KeptFlights {
    data object None : KeptFlights

    class Then(
        val flight: EndedFlight,
        val before: KeptFlights,
    ) : KeptFlights
}

/** Whether connections that end hand their flight recording on. */
sealed interface Evidence {
    /** Nothing is kept: a connection's end costs this one read. */
    data object Off : Evidence

    /** Every connection that ends hands its recording on. */
    class Keeping internal constructor(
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
 * Where the flight recordings of ended connections are kept while a test runs, so a failed test can write what every
 * connection it touched saw. Off unless [keep] was called; a QUIC engine hands each ending connection's recording to
 * [add].
 */
object FlightEvidence {
    private val state = AtomicReference<Evidence>(Evidence.Off)

    fun current(): Evidence = state.load()

    /** Starts keeping the recording of every connection that ends from now on, unless it is kept already. */
    fun keep(): KeepStart =
        if (state.compareAndSet(Evidence.Off, Evidence.Keeping(KeptFlights.None))) KeepStart.Started else KeepStart.Joined

    /** Stops keeping and returns what was kept, oldest first. */
    fun release(): List<EndedFlight> {
        val last = state.exchange(Evidence.Off)
        val kept = ArrayList<EndedFlight>()
        var at =
            when (last) {
                is Evidence.Off -> KeptFlights.None
                is Evidence.Keeping -> last.kept
            }
        while (true) {
            when (at) {
                is KeptFlights.None -> return kept.asReversed()
                is KeptFlights.Then -> {
                    kept += at.flight
                    at = at.before
                }
            }
        }
    }

    /** Any thread: keeps [flight] while keeping is on. */
    fun add(flight: EndedFlight) {
        while (true) {
            when (val seen = state.load()) {
                is Evidence.Off -> return
                is Evidence.Keeping ->
                    if (state.compareAndSet(seen, Evidence.Keeping(KeptFlights.Then(flight, seen.kept)))) return
            }
        }
    }
}
