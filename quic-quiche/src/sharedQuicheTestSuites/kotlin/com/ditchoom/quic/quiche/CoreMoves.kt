package com.ditchoom.quic.quiche

import com.ditchoom.address.Host
import com.ditchoom.io.datagram.PeerKey
import com.ditchoom.leakkit.leakedMemory
import com.ditchoom.quic.QuicClientOptions
import com.ditchoom.quic.quiche.core.conn.FlightSize
import com.ditchoom.quic.quiche.core.edge.ConnectDeadline
import com.ditchoom.quic.quiche.core.edge.CoreClient
import com.ditchoom.quic.quiche.core.edge.EdgeEnd
import com.ditchoom.quic.quiche.core.edge.OnSetupLane
import com.ditchoom.quic.quiche.core.edge.coreConnect
import com.ditchoom.quic.quiche.core.path.Need
import com.ditchoom.quic.quiche.core.testing.RealClock
import com.ditchoom.quic.quiche.core.testing.RealTime
import com.ditchoom.quic.quiche.core.time.RttPrior
import com.ditchoom.quic.quiche.core.udp.SocketTicket
import com.ditchoom.quic.read
import com.ditchoom.trace.TraceEvent
import com.ditchoom.trace.TraceSink
import com.ditchoom.transport.TransportConfig
import kotlinx.coroutines.delay
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource

private val realClock = RealClock(RealTime.ToConvert)

// A client-initiated move (RFC 9000 §9) asked of a core connection's parts on its loop, as no public call asks one: a
// second socket opens on the address asked for, its path is probed, and the connection moves once it validates. Shared
// by the interop endpoint's migrating transfer and the device tests that move a connection.

/** A core client connection to [host]:[port] (an address literal), with a flight recording large enough to read its moves from. */
internal suspend fun connectCoreClient(
    host: String,
    port: Int,
    serverName: String,
    options: QuicClientOptions,
    timeout: Duration,
): CoreClient =
    coreConnect(
        host = Host(host),
        port = port,
        identity = Host(serverName),
        options = options,
        factory = leakedMemory(),
        api = OnSetupLane.run { quicheApi },
        deadline = ConnectDeadline.after(timeout, realClock.clocks),
        readPolicy = TransportConfig.Default.readPolicy,
        writePolicy = TransportConfig.Default.writePolicy,
        flight = MOVES_FLIGHT,
        loops = realClock.loops,
    )

/** Enough flight records that the path marks of a move outlive the datagrams recorded while it is probed. */
private val MOVES_FLIGHT = FlightSize(records = 1 shl 15)

/** The wildcard address of [client]'s family: a socket bound there lands on the address the route to the peer leaves from. */
internal fun wildcardOf(client: CoreClient): PeerKey =
    client.parts.carried
        .read()
        .local
        .anyOfItsFamily()

/** What one move came to: carried by the new socket, a typed refusal of its last attempt, or neither within its budget. */
internal sealed interface MoveOutcome {
    class Moved(
        val port: Int,
        val attempts: Int,
    ) : MoveOutcome

    class Unmoved(
        val why: UnmovedWhy,
        val attempts: Int,
    ) : MoveOutcome

    class Hung(
        val budget: Duration,
        val marks: List<String>,
    ) : MoveOutcome
}

/**
 * Why a move was not made, named for the path mark the connection recorded. The names are the ones the interop gate's
 * signatures read (`first_unmoved`).
 */
internal enum class UnmovedWhy(
    val mark: String,
) {
    /** The peer's transport parameters forbid active migration: the connection declined the new path. */
    PeerForbids("Refused"),

    /** No spare connection id from the peer was in hand, so the optional move was let pass. */
    NoSpareConnectionId("Skipped"),

    /** The second socket could not be opened. */
    LocalPathUnavailable("OpenRefused"),

    /** The socket's io opens no second socket. */
    BackendCannotMigrate("NoSecond"),
    ;

    companion object {
        fun ofMark(mark: String): UnmovedWhy? = entries.firstOrNull { it.mark == mark }
    }
}

internal fun MoveOutcome.describe(): String =
    when (this) {
        is MoveOutcome.Moved -> "Succeeded port=$port attempts=$attempts"
        is MoveOutcome.Unmoved -> "${why.name} attempts=$attempts"
        is MoveOutcome.Hung -> "Hung (not carried within $budget; path marks $marks)"
    }

/** An optional move with no spare id in hand is let pass; it can clear once the peer issues an id. Tries per move. */
private const val SPARE_ID_ATTEMPTS = 5
private val SPARE_ID_WAIT = 100.milliseconds

/** How often a move's progress is read: the socket that carries, and every [MARK_EVERY]th time the path marks. */
private val MOVE_POLL = 20.milliseconds

/** The flight recording is read every this many polls: a read copies the whole ring. */
private const val MARK_EVERY = 5

/**
 * One optional move of [client] onto [bind]'s address, asked again while the peer may still issue a spare id, within
 * [budget]. A move is made once another socket carries the connection.
 */
internal suspend fun moveOnce(
    client: CoreClient,
    bind: PeerKey,
    budget: Duration = 20.seconds,
): MoveOutcome {
    val deadline = TimeSource.Monotonic.markNow() + budget
    var attempts = 0
    while (true) {
        attempts++
        val from = client.parts.carried.read()
        val since = lastEventAt(client)
        client.parts.migrate(bind, RttPrior.CONFIGURED, from.network, need = Need.Optional)
        when (val answered = awaitMove(client, from.ticket, since, deadline)) {
            is Awaited.Carried -> return MoveOutcome.Moved(answered.port, attempts)
            is Awaited.Refused ->
                if (answered.why != UnmovedWhy.NoSpareConnectionId || attempts == SPARE_ID_ATTEMPTS) {
                    return MoveOutcome.Unmoved(answered.why, attempts)
                } else {
                    delay(SPARE_ID_WAIT)
                }
            is Awaited.TimedOut -> return MoveOutcome.Hung(budget, answered.marks)
        }
    }
}

private sealed interface Awaited {
    class Carried(
        val port: Int,
    ) : Awaited

    class Refused(
        val why: UnmovedWhy,
    ) : Awaited

    class TimedOut(
        val marks: List<String>,
    ) : Awaited
}

/** Waits for another socket than [ticket]'s to carry, or a refusal marked after [since], until [deadline]. */
private suspend fun awaitMove(
    client: CoreClient,
    ticket: SocketTicket,
    since: Duration,
    deadline: TimeSource.Monotonic.ValueTimeMark,
): Awaited {
    var polls = 0
    while (deadline.hasNotPassedNow()) {
        val carried = client.parts.carried.read()
        if (carried.ticket != ticket) return Awaited.Carried(carried.local.port)
        when (val end = client.connection.end()) {
            is EdgeEnd.Open -> Unit
            is EdgeEnd.Ended -> throw IllegalStateException("the connection ended while it moved: ${end.end}")
        }
        if (++polls % MARK_EVERY == 0) {
            marksSince(client, since).firstNotNullOfOrNull(UnmovedWhy::ofMark)?.let { return Awaited.Refused(it) }
        }
        delay(MOVE_POLL)
    }
    return Awaited.TimedOut(marksSince(client, since))
}

/** The path marks the connection recorded after [since], oldest first. */
private suspend fun marksSince(
    client: CoreClient,
    since: Duration,
): List<String> {
    val marks = ArrayList<String>()
    client.connection.dumpFlight(TraceSink { event -> if (event is TraceEvent.PathState && event.at > since) marks += event.phase })
    return marks
}

/** When the connection recorded its latest event, so a move's marks are told from earlier ones. */
private suspend fun lastEventAt(client: CoreClient): Duration {
    var last = Duration.ZERO
    client.connection.dumpFlight(TraceSink { event -> if (event.at > last) last = event.at })
    return last
}
