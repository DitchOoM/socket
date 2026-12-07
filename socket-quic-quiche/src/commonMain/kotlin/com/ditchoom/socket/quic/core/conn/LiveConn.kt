@file:OptIn(ExperimentalAtomicApi::class)

package com.ditchoom.socket.quic.core.conn

import com.ditchoom.socket.quic.QuicRole
import com.ditchoom.socket.quic.core.edge.publicEndOf
import com.ditchoom.socket.quic.core.life.ConnEnd
import com.ditchoom.socket.quic.core.life.Life
import com.ditchoom.socket.quic.core.observe.Published
import com.ditchoom.socket.quic.describe
import com.ditchoom.socket.testkit.trace.FlightSide
import com.ditchoom.socket.testkit.trace.LiveAnswer
import com.ditchoom.socket.testkit.trace.LiveFlight
import com.ditchoom.socket.testkit.trace.LiveFlights
import com.ditchoom.socket.testkit.trace.LiveRead
import com.ditchoom.socket.testkit.trace.LiveTicket
import com.ditchoom.socket.testkit.trace.LiveWatch
import com.ditchoom.socket.testkit.trace.TraceEvent
import com.ditchoom.socket.testkit.trace.TraceSink
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi

/** [conn]'s place among a stalled test's live connections, when a stall watch is on; one read when it is not. */
internal fun liveTicketOf(
    conn: Conn,
    role: QuicRole,
    flight: ConnFlight,
): LiveTicket =
    when (LiveFlights.state()) {
        is LiveWatch.Off -> LiveTicket.Unwatched
        is LiveWatch.On -> LiveFlights.register(LiveConn(conn, role, flight))
    }

/**
 * A live connection, as a stalled test's watch reads it from its own thread: the operation trail at once, which any
 * thread reads, and the flight ring from whoever next holds the connection, the only thread that may read it.
 */
private class LiveConn(
    private val conn: Conn,
    role: QuicRole,
    private val flight: ConnFlight,
) : LiveFlight {
    override val side: FlightSide =
        when (role) {
            QuicRole.Client -> FlightSide.Client
            QuicRole.Server -> FlightSide.Server
        }

    override fun ask(): LiveAnswer = RingAsk(nameOf(conn.life()), flight.opsNow()).also { conn.submit(it, CallerPlace.HandToLoop) }
}

/** Work that writes the connection's whole recording, ring and op trail, inside it; read from any thread as it stands. */
@Published
private class RingAsk(
    state: String,
    private val ops: List<TraceEvent>,
) : ConnWork(),
    LiveAnswer {
    private val answer = AtomicReference<LiveRead>(LiveRead.Waiting(state, ops))

    override fun read(): LiveRead = answer.load()

    override fun run(inside: Inside) {
        val events = ArrayList<TraceEvent>()
        inside.dumpFlight(TraceSink { events += it })
        answer.store(LiveRead.Answered(nameOf(inside.life()), events))
    }

    override fun gone(end: ConnEnd) {
        answer.store(LiveRead.Answered("ended (${publicEndOf(end).describe()}) before its ring was read: op trail only", ops))
    }
}

/** The connection's state for a live read, with its end in full once it has one: `Lingering (peer: transport …)`. */
private fun nameOf(life: Life): String =
    when (life) {
        is Life.Running -> "Running"
        is Life.Flushing -> "Flushing (${publicEndOf(life.end).describe()})"
        is Life.Handed -> "Handed (${publicEndOf(life.end).describe()})"
        is Life.Lingering -> "Lingering (${publicEndOf(life.end).describe()})"
        is Life.Ended -> "Ended (${publicEndOf(life.end).describe()})"
    }
