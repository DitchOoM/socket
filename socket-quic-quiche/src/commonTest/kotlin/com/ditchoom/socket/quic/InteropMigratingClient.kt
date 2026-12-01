package com.ditchoom.socket.quic

import com.ditchoom.socket.quic.core.edge.CoreClient
import com.ditchoom.socket.quic.core.edge.public
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.TimeSource

/**
 * `transfer` with [MOVES] client-initiated migrations (RFC 9000 §9), one every [MOVE_EVERY_BYTES] received, each onto
 * a fresh local port while the responses are still arriving. Each move is asked of the connection's parts on its loop
 * ([moveOnce]) toward the wildcard address, whose socket lands on the address the route to the peer leaves from: a new
 * port of the same address. Every move's outcome is printed as a `MIGRATION` line and the connection's totals as one
 * `MIGRATION-SUMMARY` line, so a peer that refuses or limits migration reads differently from a transfer that broke:
 * the first is a result, the second a failed download.
 */
internal suspend fun InteropHost.downloadAllMigrating(
    peer: QuicPeer.Candidates,
    options: QuicOptions,
    urls: List<InteropUrl>,
    downloads: Downloads,
) {
    val endpoint = peer.endpoints.first()
    val capture = connectionCapture()
    try {
        val client = connectCoreClient(endpoint.address.ip, endpoint.port, peer.serverName, capture.options(options), CONNECT_TIMEOUT)
        client.connection.public().asBlock { connection -> transferMoving(client, connection, urls, downloads) }
    } catch (failure: Exception) {
        capture.keep()
        throw failure
    }
    capture.discard()
}

private const val MOVES = 6
private const val MOVE_EVERY_BYTES = 1_500_000L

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
            // A move that is not carried within its budget is hung: path validation gives up after three probe timeouts
            // (RFC 9000 §8.2.4), well inside it. It is reported with the connection's state and the moves stop, while
            // the download carries on.
            val move = Move(number, afterBytes, moveOnce(client, wildcardOf(client)), started.elapsedNow().inWholeMilliseconds)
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
