package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.address.Port
import com.ditchoom.io.Begins
import com.ditchoom.io.loop.reportOnThisThread
import com.ditchoom.io.ownWork
import com.ditchoom.io.startOwed
import com.ditchoom.quic.InternalQuicApi
import com.ditchoom.quic.QuicAccept
import com.ditchoom.quic.QuicConnection
import com.ditchoom.quic.QuicError
import com.ditchoom.quic.QuicListener
import com.ditchoom.quic.QuicUnfinished
import com.ditchoom.quic.quiche.HandshakeRecord
import com.ditchoom.quic.quiche.core.conn.HandshakeFate
import com.ditchoom.quic.quiche.core.life.Tier
import com.ditchoom.quic.quiche.core.life.Tiers
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.UnfinishedWhy
import com.ditchoom.sansio.Where
import com.ditchoom.transport.ConnectionArrival
import com.ditchoom.transport.ConnectionScope
import com.ditchoom.transport.InternalSocketApi
import com.ditchoom.transport.ShutdownReport
import com.ditchoom.transport.Tallied
import com.ditchoom.transport.shutdownReportOf
import kotlinx.coroutines.supervisorScope

/** A [CoreServer] as the public [QuicListener]: each accepted connection in its public shape. */
@OptIn(InternalSocketApi::class, ExperimentalSansIoApi::class)
internal class CoreListener(
    private val server: CoreServer,
) : QuicListener,
    Tallied by server.ledgers {
    override val port: Port get() = Port(server.port)

    override suspend fun accept(): QuicAccept =
        when (val next = next()) {
            is Listened.Ready -> QuicAccept.Accepted(next.connection)
            is Listened.Closed -> QuicAccept.Closed
        }

    /**
     * The next connection the server offered (its handshake completed, or its client's 0-RTT was accepted), or
     * [Listened.Closed] once the server stopped. Nothing waits between the server's queue and the answer: a cancelled call takes no connection.
     */
    private suspend fun next(): Listened {
        while (true) {
            when (val next = server.next()) {
                is ServerNext.Stopped -> return Listened.Closed
                is ServerNext.Offered ->
                    when (val offered = next.connection.shaken()) {
                        is Shaken.Ready -> return Listened.Ready(offered.connection)
                        is Shaken.NeverEstablished -> next.connection.abandon(QuicError.NoError)
                    }
            }
        }
    }

    /**
     * Each handler runs on its own: one that throws has its connection closed at once by its block, one that is
     * cancelled (its listener's scope ended) has its connection closed gracefully with NO_ERROR, and the listener
     * and the other connections go on. [group] and [onDrain] are the owner's: the owner's listener takes them and calls
     * this with its own handler only, so a listener is never served unowned.
     */
    override suspend fun serve(
        group: (ConnectionArrival) -> ConnectionScope,
        onDrain: suspend QuicConnection.() -> Unit,
        handler: suspend QuicConnection.() -> Unit,
    ) = supervisorScope {
        while (true) {
            when (val accepted = next()) {
                is Listened.Closed -> break
                // Always: the offer made this connection the handler's to close (its block ends it).
                is Listened.Ready ->
                    startOwed(ownWork, Begins.Always, work = { handled(accepted.connection, handler) }) { }
            }
        }
    }

    /**
     * Runs [handler] as [connection]'s block. An exception it throws has closed that connection at once and goes no
     * further; an `Error` reaches the thread's uncaught handler, as the process tier says.
     */
    private suspend fun handled(
        connection: CoreQuicConnection,
        handler: suspend QuicConnection.() -> Unit,
    ) {
        handlerCode(failed = ::connectionHandlerFailed) { connection.asBlock { it.handler() } }
    }

    override suspend fun stopAccepting() = server.stopAccepting()

    @InternalQuicApi
    override suspend fun closeAll(): ShutdownReport {
        val letGo = server.close()
        val at = Where.Link("quic-server:${server.port}")
        val datagrams =
            server.counts.datagramsUnsent
                .coerceAtMost(DATAGRAM_COUNT_CAP)
                .toInt()
        val unsent =
            if (datagrams == 0) emptyList() else listOf(QuicUnfinished(at, UnfinishedWhy.LimitReached, emptyList(), datagrams))
        val unfinished = unsent.plusHeld(letGo) { at }
        return if (unfinished.isEmpty()) ShutdownReport.Clean else shutdownReportOf(unfinished)
    }
}

/** A connection handler's failure is its connection's alone, an `Error` excepted. */
private fun connectionHandlerFailed(failure: Throwable) {
    when (Tiers.of(failure)) {
        Tier.Connection -> Unit
        Tier.Process -> reportOnThisThread(failure)
    }
}

/** What an offered server connection came to once its handshake was decided. */
private sealed interface Shaken {
    class Ready(
        val connection: CoreQuicConnection,
    ) : Shaken

    /** Offered at its client's 0-RTT, it ended before its handshake completed. */
    data object NeverEstablished : Shaken
}

/** What the listener's next wait came to. */
private sealed interface Listened {
    class Ready(
        val connection: CoreQuicConnection,
    ) : Listened

    /** The server stopped: nothing more is offered. */
    data object Closed : Listened
}

/**
 * This connection in its public shape, as the server offered it: once its handshake completed or its client's 0-RTT
 * was accepted. One that ended since without completing its handshake is never handed out. The edge records what the handshake
 * settled before the server offers the connection, so nothing waits here.
 */
private fun CoreConnection.shaken(): Shaken =
    when (val end = end()) {
        is EdgeEnd.Open -> asSettled()
        is EdgeEnd.Ended ->
            when (end.handshake) {
                is HandshakeFate.Completed -> asSettled()
                is HandshakeFate.NotCompleted -> Shaken.NeverEstablished
            }
    }

private fun CoreConnection.asSettled(): Shaken =
    when (val by = edge.handshake.value) {
        is HandshakeRecord.Settled -> Shaken.Ready(settled(by))
        HandshakeRecord.Pending -> Shaken.NeverEstablished
    }
