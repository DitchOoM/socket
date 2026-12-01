package com.ditchoom.socket.quic

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.socket.quic.core.conn.FlightSize
import com.ditchoom.socket.quic.core.edge.CoreClient
import com.ditchoom.socket.quic.core.edge.EdgeEnd
import com.ditchoom.socket.quic.core.edge.coreConnect
import com.ditchoom.socket.quic.core.edge.coreQuicheApi
import com.ditchoom.socket.quic.core.edge.public
import com.ditchoom.socket.quic.core.path.Need
import com.ditchoom.socket.quic.core.time.RttPrior
import com.ditchoom.socket.quic.core.udp.SocketTicket
import com.ditchoom.socket.testkit.trace.TraceEvent
import com.ditchoom.socket.testkit.trace.TraceSink
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource

/**
 * `transfer` with [MOVES] client-initiated migrations (RFC 9000 §9), one every [MOVE_EVERY_BYTES] received, each onto
 * a fresh local port while the responses are still arriving. A move is asked of the connection's parts on its loop
 * ([com.ditchoom.socket.quic.core.edge.ClientParts.migrate]), toward the wildcard address, whose socket lands on the
 * address the route to the peer leaves from: a new port of the same address. Every move's outcome is printed as a
 * `MIGRATION` line and the connection's totals as one `MIGRATION-SUMMARY` line, so a peer that refuses or limits
 * migration reads differently from a transfer that broke: the first is a result, the second a failed download.
 */
internal suspend fun InteropHost.downloadAllMigrating(
    peer: QuicPeer.Candidates,
    options: QuicOptions,
    urls: List<InteropUrl>,
    downloads: Downloads,
) {
    val endpoint = peer.endpoints.first()
    val capture = connectionCapture()
    val traced = capture.options(options)
    val client =
        try {
            coreConnect(
                host = endpoint.address.ip,
                port = endpoint.port,
                serverName = peer.serverName,
                options = traced,
                factory = BufferFactory.network(),
                api = coreQuicheApi,
                timeout = CONNECT_TIMEOUT,
                readPolicy = resolveStreamReadPolicy(traced),
                writePolicy = resolveStreamWritePolicy(traced),
                flight = MOVES_FLIGHT,
            )
        } catch (failure: Exception) {
            capture.keep()
            throw failure
        }
    try {
        client.connection.public().asBlock { connection -> transferMoving(client, connection, urls, downloads) }
    } catch (failure: Exception) {
        capture.keep()
        throw failure
    }
    capture.discard()
}

private const val MOVES = 6
private const val MOVE_EVERY_BYTES = 1_500_000L

/**
 * How long one move may take, retries included. Path validation gives up after three probe timeouts
 * (RFC 9000 §8.2.4), well under this, so a move that outlasts it is hung: it is reported with the connection's
 * state and the moves stop, while the download carries on.
 */
private val MOVE_BUDGET = 20.seconds

/** An optional move with no spare id in hand is let pass; it can clear once the peer issues an id. Tries per move. */
private const val SPARE_ID_ATTEMPTS = 5
private val SPARE_ID_WAIT = 100.milliseconds

/** How often a move's progress is read: the socket that carries, and the flight recording's path marks. */
private val MOVE_POLL = 20.milliseconds

/** Enough flight records that the path marks of a move outlive the datagrams recorded while it is probed. */
private val MOVES_FLIGHT = FlightSize(records = 1 shl 15)

/** What one move came to: carried by the new socket, a typed refusal of its last attempt, or neither in [MOVE_BUDGET]. */
private sealed interface MoveOutcome {
    class Moved(
        val port: Int,
        val attempts: Int,
    ) : MoveOutcome

    class Unmoved(
        val why: UnmovedWhy,
        val attempts: Int,
    ) : MoveOutcome

    class Hung(
        val marks: List<String>,
    ) : MoveOutcome
}

/**
 * Why a move was not made, named for the path mark the connection recorded. The names are the ones the gate's
 * signatures read (`first_unmoved`).
 */
private enum class UnmovedWhy(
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

private class Move(
    val number: Int,
    val afterBytes: Long,
    val outcome: MoveOutcome,
    val tookMillis: Long,
) {
    val succeeded: Boolean get() = outcome is MoveOutcome.Moved
}

private fun MoveOutcome.describe(): String =
    when (this) {
        is MoveOutcome.Moved -> "Succeeded port=$port attempts=$attempts"
        is MoveOutcome.Unmoved -> "${why.name} attempts=$attempts"
        is MoveOutcome.Hung -> "Hung (not carried within $MOVE_BUDGET; path marks $marks)"
    }

private suspend fun transferMoving(
    client: CoreClient,
    connection: QuicConnection,
    urls: List<InteropUrl>,
    downloads: Downloads,
) {
    val received = ReceivedBytes()
    val moves = mutableListOf<Move>()
    coroutineScope {
        val transfer = async { connection.downloadAll(urls, downloads, received) }
        for (number in 1..MOVES) {
            val threshold = number * MOVE_EVERY_BYTES
            while (received.total() < threshold && !transfer.isCompleted) delay(5.milliseconds)
            if (transfer.isCompleted) break
            val started = TimeSource.Monotonic.markNow()
            val afterBytes = received.total()
            val move = Move(number, afterBytes, moveOnce(client), started.elapsedNow().inWholeMilliseconds)
            moves += move
            println(
                "MIGRATION move=${move.number} afterBytes=${move.afterBytes} result=${move.outcome.describe()} tookMs=${move.tookMillis}",
            )
            if (move.outcome is MoveOutcome.Hung) {
                printConnectionState("MIGRATION-HUNG", connection)
                break
            }
            if (!move.succeeded && moves.count { !it.succeeded } == 1) printConnectionState("MIGRATION-UNMOVED", connection)
        }
        transfer.await()
    }
    val succeeded = moves.count { it.succeeded }
    val leadingSuccesses = moves.takeWhile { it.succeeded }.size
    val firstUnmoved =
        moves
            .filter { !it.succeeded }
            .take(1)
            .joinToString { "move ${it.number}: ${it.outcome.describe()}" }
            .ifEmpty { "none" }
    println(
        "MIGRATION-SUMMARY attempted=${moves.size} succeeded=$succeeded consecutive=$leadingSuccesses " +
            "firstUnmoved=$firstUnmoved carriedPort=${client.parts.carried.read().local.port} bytes=${received.total()}",
    )
}

/** One move, asked again while the peer may still issue a spare id. */
private suspend fun moveOnce(client: CoreClient): MoveOutcome {
    val deadline = TimeSource.Monotonic.markNow() + MOVE_BUDGET
    var attempts = 0
    while (true) {
        attempts++
        val from = client.parts.carried.read()
        val since = lastMarkAt(client)
        val wildcard = PathKey(from.local.family, 0, 0L, 0L)
        client.parts.migrate(wildcard, RttPrior.CONFIGURED, from.network, need = Need.Optional)
        when (val answered = awaitMove(client, from.ticket, since, deadline)) {
            is Awaited.Carried -> return MoveOutcome.Moved(answered.port, attempts)
            is Awaited.Refused ->
                if (answered.why != UnmovedWhy.NoSpareConnectionId || attempts == SPARE_ID_ATTEMPTS) {
                    return MoveOutcome.Unmoved(answered.why, attempts)
                } else {
                    delay(SPARE_ID_WAIT)
                }
            is Awaited.TimedOut -> return MoveOutcome.Hung(answered.marks)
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
        if (client.connection.end() is EdgeEnd.Ended) throw IllegalStateException("the connection ended while it moved")
        if (++polls % MARK_EVERY == 0) {
            marksSince(client, since).firstNotNullOfOrNull(UnmovedWhy::ofMark)?.let { return Awaited.Refused(it) }
        }
        delay(MOVE_POLL)
    }
    return Awaited.TimedOut(marksSince(client, since))
}

/** The flight recording is read every this many polls: a read copies the whole ring. */
private const val MARK_EVERY = 5

/** The path marks the connection recorded after [since], oldest first. */
private suspend fun marksSince(
    client: CoreClient,
    since: Duration,
): List<String> = pathMarks(client).filter { it.at > since }.map { it.phase }

/** When the connection recorded its latest event, so a move's marks are told from earlier ones. */
private suspend fun lastMarkAt(client: CoreClient): Duration {
    var last = Duration.ZERO
    client.connection.dumpFlight(TraceSink { event -> if (event.at > last) last = event.at })
    return last
}

private suspend fun pathMarks(client: CoreClient): List<TraceEvent.PathState> {
    val marks = ArrayList<TraceEvent.PathState>()
    client.connection.dumpFlight(TraceSink { event -> if (event is TraceEvent.PathState) marks += event })
    return marks
}
