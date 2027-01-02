package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.address.Port
import com.ditchoom.io.Begins
import com.ditchoom.io.Deadline
import com.ditchoom.io.loop.reportOnThisThread
import com.ditchoom.io.ownWork
import com.ditchoom.io.startOwed
import com.ditchoom.quic.InternalQuicApi
import com.ditchoom.quic.QuicAccept
import com.ditchoom.quic.QuicConnection
import com.ditchoom.quic.QuicError
import com.ditchoom.quic.QuicListener
import com.ditchoom.quic.QuicUnfinished
import com.ditchoom.quic.WaitEnd
import com.ditchoom.quic.quiche.HandshakeRecord
import com.ditchoom.quic.quiche.core.conn.HandshakeFate
import com.ditchoom.quic.quiche.core.life.Tier
import com.ditchoom.quic.quiche.core.life.Tiers
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.UnfinishedWhy
import com.ditchoom.sansio.Where
import com.ditchoom.transport.ConnectionArrival
import com.ditchoom.transport.ConnectionScope
import com.ditchoom.transport.ShutdownReport
import com.ditchoom.transport.Tallied
import com.ditchoom.transport.shutdownReportOf
import kotlinx.coroutines.supervisorScope

/** A [CoreServer] as the public [QuicListener]: each accepted connection in its public shape. */
@OptIn(ExperimentalSansIoApi::class)
internal class CoreListener<C : QuicConnection>(
    private val server: CoreServer,
    private val serves: Serves<C>,
) : QuicListener<C>,
    Tallied by server.ledgers {
    override val port: Port get() = Port(server.port)

    override suspend fun accept(wait: Deadline): QuicAccept<C> {
        // One end for the whole call, over every connection that turns out never to have been established.
        val until = WaitEnd.of(wait.toDuration(), server.clock)
        return next { if (wait is Deadline.Within) server.next(until) else server.next() }
    }

    /**
     * The next connection [offers] says the server offered (its handshake completed, or its client's 0-RTT was accepted), or what ended the
     * wait. Nothing waits between the server's queue and the answer: a cancelled call takes no connection.
     */
    private suspend inline fun next(offers: () -> ServerNext): QuicAccept<C> {
        while (true) {
            when (val next = offers()) {
                is ServerNext.Stopped -> return QuicAccept.StoppedAccepting
                is ServerNext.Late -> return QuicAccept.DeadlinePassed
                is ServerNext.Offered ->
                    when (val offered = next.connection.shaken()) {
                        is Shaken.Ready -> return QuicAccept.Accepted(serves.connection(next.connection, offered.by))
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
        onDrain: suspend C.() -> Unit,
        handler: suspend C.() -> Unit,
    ) = supervisorScope {
        while (true) {
            when (val accepted = next { server.next() }) {
                is QuicAccept.StoppedAccepting, is QuicAccept.DeadlinePassed -> break
                // Always: the offer made this connection the handler's to close (its block ends it).
                is QuicAccept.Accepted ->
                    startOwed(ownWork, Begins.Always, work = { handled(accepted.connection, handler) }) { }
            }
        }
    }

    /**
     * Runs [handler] as [connection]'s block. An exception it throws has closed that connection at once and goes no
     * further; an `Error` reaches the thread's uncaught handler, as the process tier says.
     */
    private suspend fun handled(
        connection: C,
        handler: suspend C.() -> Unit,
    ) {
        handlerCode(failed = ::appCodeFailed) { serves.core(connection).asBlock { connection.handler() } }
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
        // May it say Confirmed? Yes, for its own part: a listener holds no stream data, only the datagrams it could not send (counted above) and a lent
        // channel. The data of each connection it accepted is that connection's own report, which the owner of the listener collects.
        return shutdownReportOf(unfinished)
    }
}

/** What the app's own code throws, a connection handler or a ticket cache, ends that code alone; an `Error` reaches the thread's uncaught handler. */
internal fun appCodeFailed(failure: Throwable) {
    when (Tiers.of(failure)) {
        Tier.Connection -> Unit
        Tier.Process -> reportOnThisThread(failure)
    }
}

/** What an offered server connection came to once its handshake was decided. */
private sealed interface Shaken {
    /** Its handshake settled what [by] says. */
    class Ready(
        val by: HandshakeRecord.Settled,
    ) : Shaken

    /** Offered at its client's 0-RTT, it ended before its handshake completed. */
    data object NeverEstablished : Shaken
}

/**
 * What this connection's handshake settled, as the server offered it: once its handshake completed or its client's 0-RTT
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
        is HandshakeRecord.Settled -> Shaken.Ready(by)
        HandshakeRecord.Pending -> Shaken.NeverEstablished
    }
