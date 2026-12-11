@file:OptIn(ExperimentalAtomicApi::class)

package com.ditchoom.trace

import com.ditchoom.transport.trace.TraceEvent
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi

/** A connection still running, whose recording a stalled test reads from a thread of its own. */
interface LiveFlight {
    val side: FlightSide

    /** Any thread: asks for the recording; the thread that holds the connection answers when it next runs it. */
    fun ask(): LiveAnswer
}

/** A live connection's answer to [LiveFlight.ask], read as it stands. */
fun interface LiveAnswer {
    /** Any thread: the answer so far. */
    fun read(): LiveRead
}

/** What a live connection's recording came to when it was read. */
sealed interface LiveRead {
    /** [state] names the connection's life; [events] is its recording. */
    val state: String
    val events: List<TraceEvent>

    /** The connection's holder wrote its whole recording. */
    data class Answered(
        override val state: String,
        override val events: List<TraceEvent>,
    ) : LiveRead

    /** The holder has not answered: [events] is what any thread may read without it. */
    data class Waiting(
        override val state: String,
        override val events: List<TraceEvent>,
    ) : LiveRead
}

/** A connection's place in [LiveFlights], given up when the connection is freed. */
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
sealed interface LiveWatch {
    data object Off : LiveWatch

    data object On : LiveWatch
}

/** Whether connections that start are listed, and the list. */
private sealed interface Watching {
    data object Off : Watching

    class On(
        val tickets: Tickets,
    ) : Watching
}

/**
 * The connections running while a test's stall watch is on, so that a test body that hangs can have every live
 * connection's recording written while it still runs. Off unless [start] was called: a connection's start then costs
 * one read of [state]. Lock-free; listing a connection and reading the list take no lock.
 */
object LiveFlights {
    private val state = AtomicReference<Watching>(Watching.Off)

    /** Whether connections that start are listed now. */
    fun state(): LiveWatch =
        when (state.load()) {
            is Watching.Off -> LiveWatch.Off
            is Watching.On -> LiveWatch.On
        }

    /** Starts listing every connection that starts from now on, with an empty list. */
    fun start() {
        state.store(Watching.On(Tickets.None))
    }

    /** Stops listing and forgets the list. */
    fun stop() {
        state.store(Watching.Off)
    }

    /** Any thread, when a connection starts: lists [flight] while watching. */
    fun register(flight: LiveFlight): LiveTicket {
        val ticket = Listed(flight)
        while (true) {
            when (val seen = state.load()) {
                is Watching.Off -> return LiveTicket.Unwatched
                is Watching.On -> if (state.compareAndSet(seen, Watching.On(Tickets.Then(ticket, seen.tickets)))) return ticket
            }
        }
    }

    /** Every listed connection not yet freed, oldest first. */
    fun running(): List<LiveFlight> {
        val found = ArrayList<LiveFlight>()
        var at =
            when (val seen = state.load()) {
                is Watching.Off -> Tickets.None
                is Watching.On -> seen.tickets
            }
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
}
