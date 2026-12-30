package com.ditchoom.quic.quiche

import com.ditchoom.address.Dial
import com.ditchoom.quic.QuicClientOptions
import com.ditchoom.quic.QuicConnection
import com.ditchoom.quic.describe
import com.ditchoom.quic.quiche.core.edge.CoreClient
import com.ditchoom.quic.quiche.core.edge.public
import com.ditchoom.quic.read
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.selects.select
import kotlin.time.TimeSource

/**
 * `transfer` with [MOVES] client-initiated migrations (RFC 9000 §9), one every [MOVE_EVERY_BYTES] received, each onto
 * a fresh local port while the responses are still arriving: the readers hold at each threshold until its move is made
 * ([MovePace]), so a transfer faster than the moves cannot finish before them. Each move is asked of the connection's
 * parts on its loop ([moveOnce]) toward the wildcard address, whose socket lands on the address the route to the peer
 * leaves from: a new port of the same address. Every move's outcome is printed as a `MIGRATION` line and the
 * connection's totals as one `MIGRATION-SUMMARY` line, so a peer that refuses or limits migration reads differently from
 * a transfer that broke: the first is a result, the second a failed download.
 */
internal suspend fun InteropHost.downloadAllMigrating(
    peer: Dial.Endpoints,
    options: QuicClientOptions,
    urls: List<InteropUrl>,
    downloads: Downloads,
) {
    val endpoint = peer.first
    val capture = connectionCapture()
    try {
        val client =
            connectCoreClient(
                endpoint.ip.toString(),
                endpoint.port.number,
                peer.identity.certificateHost,
                capture.options(options),
                CONNECT_TIMEOUT,
            )
        client.connection.public().asBlock { connection -> transferMoving(client, connection, urls, downloads) }
    } catch (failure: Exception) {
        capture.keep()
        throw failure
    }
    capture.discard()
}

/** More moves than a client has spare ids at a limit of 8: each move has to give back what it used, whatever the peer does with the path left. */
private const val MOVES = 10

/** Ten of them are below the 10 MB the runner's transfer has. */
private const val MOVE_EVERY_BYTES = 900_000L

private class Move(
    val number: Int,
    val afterBytes: Long,
    val outcome: MoveOutcome,
    val tookMillis: Long,
) {
    val succeeded: Boolean get() = outcome is MoveOutcome.Moved
}

private suspend fun transferMoving(
    client: CoreClient,
    connection: QuicConnection,
    urls: List<InteropUrl>,
    downloads: Downloads,
) {
    val pace = MovePace(MOVES, MOVE_EVERY_BYTES)
    val received = ReceivedBytes(pace)
    val moves = mutableListOf<Move>()
    coroutineScope {
        val transfer = async { connection.downloadAll(urls, downloads, received) }
        try {
            moveWhileTransferring(client, connection, pace, transfer, moves)
        } finally {
            pace.releaseAll()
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
    printLine(
        "MIGRATION-SUMMARY attempted=${moves.size} succeeded=$succeeded consecutive=$leadingSuccesses " +
            "firstUnmoved=$firstUnmoved carriedPort=${client.parts.carried.read().local.port} bytes=${received.total()}",
    )
}

/** Makes each move once a reader holds at its threshold, until the moves are made, one hangs, or the transfer ended. */
private suspend fun moveWhileTransferring(
    client: CoreClient,
    connection: QuicConnection,
    pace: MovePace,
    transfer: Deferred<Unit>,
    moves: MutableList<Move>,
) {
    for (number in 1..MOVES) {
        val turn =
            select {
                pace.due(number).onAwait { MoveTurn.Due(it) }
                transfer.onJoin { MoveTurn.TransferEnded }
            }
        val afterBytes =
            when (turn) {
                is MoveTurn.Due -> turn.afterBytes
                MoveTurn.TransferEnded -> return
            }
        val started = TimeSource.Monotonic.markNow()
        // A move that is not carried within its budget is hung: path validation gives up after three probe timeouts
        // (RFC 9000 §8.2.4), well inside it. It is reported with the connection's state and the moves stop, while
        // the download carries on.
        val move = Move(number, afterBytes, moveOnce(client, wildcardOf(client)), started.elapsedNow().inWholeMilliseconds)
        moves += move
        pace.moved(number)
        printLine(
            "MIGRATION move=${move.number} afterBytes=${move.afterBytes} result=${move.outcome.describe()} tookMs=${move.tookMillis}",
        )
        if (move.outcome is MoveOutcome.Hung) {
            printConnectionState("MIGRATION-HUNG", connection)
            return
        }
        if (!move.succeeded && moves.count { !it.succeeded } == 1) printConnectionState("MIGRATION-UNMOVED", connection)
    }
}

/** What the mover waits for next: a reader held at the next move's threshold, or the transfer's end below it. */
private sealed interface MoveTurn {
    class Due(
        val afterBytes: Long,
    ) : MoveTurn

    object TransferEnded : MoveTurn
}

/**
 * Holds the readers of a migrating transfer at each of [moves] thresholds, [every] bytes apart, until the mover made that
 * move: each move is made while the responses are still arriving, however fast they arrive.
 */
internal class MovePace(
    moves: Int,
    private val every: Long,
) : ReadPace {
    /** Completed by the first reader at each threshold, with the bytes received then. */
    private val due = List(moves) { CompletableDeferred<Long>() }
    private val made = List(moves) { CompletableDeferred<Unit>() }

    override suspend fun reached(total: Long) {
        for (i in due.indices) {
            if (total < (i + 1) * every) return
            due[i].complete(total)
            made[i].await()
        }
    }

    /** The bytes received when a reader first held at move [number]'s threshold. */
    fun due(number: Int): Deferred<Long> = due[number - 1]

    /** Move [number] was made, or tried: its readers read on. */
    fun moved(number: Int) {
        made[number - 1].complete(Unit)
    }

    /** No more moves: every reader reads on. */
    fun releaseAll() = made.forEach { it.complete(Unit) }
}
