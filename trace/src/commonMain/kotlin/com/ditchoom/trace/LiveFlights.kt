@file:OptIn(ExperimentalAtomicApi::class)

package com.ditchoom.trace

import com.ditchoom.outcome.Value
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi

/** A connection still running, whose recording a stalled test reads from a thread of its own. */
@InternalTraceApi
interface LiveFlight {
    val side: FlightSide

    /** Any thread: asks for the recording; the thread that holds the connection answers when it next runs it. */
    fun ask(): LiveAnswer
}

/** A live connection's answer to [LiveFlight.ask], read as it stands. */
@InternalTraceApi
fun interface LiveAnswer {
    /** Any thread: the answer so far. */
    fun read(): LiveRead
}

/** What a live connection's recording came to when it was read. */
@InternalTraceApi
sealed interface LiveRead {
    /** [state] names the connection's life; [events] is its recording. */
    val state: String
    val events: List<TraceEvent>

    /** The connection's holder wrote its whole recording. */
    @Value
    class Answered(
        override val state: String,
        override val events: List<TraceEvent>,
    ) : LiveRead

    /** The holder has not answered: [events] is what any thread may read without it. */
    @Value
    class Waiting(
        override val state: String,
        override val events: List<TraceEvent>,
    ) : LiveRead
}

/** A connection's place in [LiveFlights], given up when the connection is freed. */
@InternalTraceApi
sealed interface LiveTicket {
    /** Any thread, once the connection is freed: it is no longer listed. */
    fun freed()

    /** Nothing was watching when the connection started: there is nothing to give up. */
    data object Unwatched : LiveTicket {
        override fun freed() = Unit
    }
}

/** A watched connection's ticket: [flight] until it is freed. */
private class Listed(
    flight: LiveFlight,
) : LiveTicket {
    val held = AtomicReference<Held>(Held.Running(flight))

    override fun freed() {
        held.store(Held.Freed)
    }
}

private sealed interface Held {
    class Running(
        val flight: LiveFlight,
    ) : Held

    data object Freed : Held
}

/** The tickets listed so far, newest first. */
private sealed interface Tickets {
    data object None : Tickets

    class Then(
        val ticket: Listed,
        val before: Tickets,
    ) : Tickets
}

/** Whether [LiveFlights] lists the connections that start: a connection reads it before it makes its [LiveFlight]. */
@InternalTraceApi
sealed interface LiveWatch {
    data object Off : LiveWatch

    data object On : LiveWatch
}

/**
 * One watch's list of the connections that started during it, from [LiveFlights.start] to its own [end]. Each watch has its
 * own, so one that ends late ends only itself, never the listing of the test that runs by then.
 */
@InternalTraceApi
class LiveListing internal constructor() {
    private val tickets = AtomicReference<Tickets>(Tickets.None)

    internal fun list(flight: LiveFlight): LiveTicket {
        val ticket = Listed(flight)
        while (true) {
            val seen = tickets.load()
            if (tickets.compareAndSet(seen, Tickets.Then(ticket, seen))) return ticket
        }
    }

    /** Every listed connection not yet freed, oldest first. */
    fun running(): List<LiveFlight> {
        val found = ArrayList<LiveFlight>()
        var at = tickets.load()
        while (true) {
            when (val node = at) {
                is Tickets.None -> return found.asReversed()
                is Tickets.Then -> {
                    when (val held = node.ticket.held.load()) {
                        is Held.Running -> found += held.flight
                        is Held.Freed -> Unit
                    }
                    at = node.before
                }
            }
        }
    }

    /** Ends this listing, if it is still the one connections are listed in, and answers what was running. */
    fun end(): List<LiveFlight> {
        LiveFlights.ended(this)
        return running()
    }
}

/** Whether connections that start are listed, and where. */
private sealed interface Watching {
    data object Off : Watching

    class On(
        val listing: LiveListing,
    ) : Watching
}

/**
 * The connections running while a test's stall watch is on, so that a test body that hangs can have every live
 * connection's recording written while it still runs. Off unless [start] was called: a connection's start then costs
 * one read of [state]. Lock-free; listing a connection and reading the list take no lock.
 */
@InternalTraceApi
object LiveFlights {
    private val state = AtomicReference<Watching>(Watching.Off)

    /** Whether connections that start are listed now. */
    fun state(): LiveWatch =
        when (state.load()) {
            is Watching.Off -> LiveWatch.Off
            is Watching.On -> LiveWatch.On
        }

    /** Starts listing every connection that starts from now on, with an empty list: until that listing's [LiveListing.end]. */
    fun start(): LiveListing = LiveListing().also { state.store(Watching.On(it)) }

    internal fun ended(listing: LiveListing) {
        val seen = state.load()
        if (seen is Watching.On && seen.listing === listing) state.compareAndSet(seen, Watching.Off).let { }
    }

    /** Any thread, when a connection starts: lists [flight] while watching. */
    fun register(flight: LiveFlight): LiveTicket =
        when (val seen = state.load()) {
            is Watching.Off -> LiveTicket.Unwatched
            is Watching.On -> seen.listing.list(flight)
        }

    /** Every connection listed now and not yet freed, oldest first. */
    fun running(): List<LiveFlight> =
        when (val seen = state.load()) {
            is Watching.Off -> emptyList()
            is Watching.On -> seen.listing.running()
        }
}
