@file:OptIn(ExperimentalAtomicApi::class)

package com.ditchoom.http.h3.webtransport

import com.ditchoom.http.h3.H3Stream
import com.ditchoom.http.tell
import com.ditchoom.quic.QuicStreamId
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.selects.select
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi

/**
 * One WebTransport session's state, shared lock-free between its owner coroutine (the CONNECT stream's handler, which
 * reads capsules and writes them) and callers on any thread. Every transition is a compare-and-set on [state]; the end
 * is set once, before anything acts on it, so every later call answers it.
 */
@PublishedApi
internal class WebTransportSessionCore internal constructor(
    /** The session id: its CONNECT stream's id. */
    val id: QuicStreamId,
    /** The connection's sessions, this one among them. */
    internal val table: WebTransportSessions,
) {
    private val state = AtomicReference<SessionState>(SessionState.Pending)

    /** Whether the end this session settled on is still being put on its CONNECT stream's wire. */
    private val wire = AtomicReference<WireEnd>(WireEnd.Idle)

    /** The session's data streams: those it opened and those the peer opened, and who handles the peer's. */
    internal val streams = WebTransportSessionStreams(this)

    /** Completed with the end once [state] holds it. */
    internal val ended = CompletableDeferred<WebTransportSessionEnd>()

    /** Completed when the CONNECT was refused or could not be answered: the session never was. */
    internal val refused = CompletableDeferred<Unit>()

    /** Completed once this side asks to drain; the owner writes WT_DRAIN_SESSION for it once. */
    internal val drainAsked = CompletableDeferred<Unit>()

    /** Who asked to drain first, once anyone has: set before [drainSeen] completes. */
    private val firstDrain = AtomicReference<DrainAsk>(DrainAsk.NotYet)

    /** Completed with whoever asked to drain first, once [state] shows it. */
    private val drainSeen = CompletableDeferred<DrainBy>()

    /** What a local close's capsule came to, completed by the owner once it has written it or could not. */
    internal val closeSent = CompletableDeferred<WebTransportCloseOutcome>()

    /** Where the session is now. */
    fun state(): SessionState = state.load()

    /** Suspends until the session has ended, and answers how. */
    suspend fun awaitEnd(): WebTransportSessionEnd = ended.await()

    /** Suspends until either side asks to drain, or the session ends first. */
    suspend fun awaitDrain(): WebTransportDrain =
        select {
            drainSeen.onAwait { WebTransportDrain.Asked(it) }
            ended.onAwait { WebTransportDrain.Ended(it) }
        }

    /**
     * Asks the peer to wind the session down (WT_DRAIN_SESSION, sent once); the session stays usable. A second ask answers
     * [WebTransportDrainAsk.AlreadyAsked] even if the session has ended since: that is this side's own history, so it does
     * not depend on whether the peer's close overtook the call.
     */
    fun askDrain(): WebTransportDrainAsk {
        if (drainAsked.isCompleted) return WebTransportDrainAsk.AlreadyAsked
        when (val now = state()) {
            is SessionState.Ended -> return WebTransportDrainAsk.Ended(now.end)
            SessionState.Pending, SessionState.NotEstablished, SessionState.Open, is SessionState.Draining -> Unit
        }
        if (!drainAsked.complete(Unit)) return WebTransportDrainAsk.AlreadyAsked
        drained(DrainBy.Local)
        return WebTransportDrainAsk.Asked
    }

    /** The peer's GOAWAY: the connection is going away, so the session should be wound down. */
    fun connectionGoingAway() = drained(DrainBy.PeerConnection)

    /**
     * Ends the session with [end] unless it has ended already, and takes it out of the table: an ended session no
     * longer counts against the connection's limit, so a peer that saw it end may open the next at once. The end is in
     * [state] before [ended] completes, so a caller that saw [ended] sees it there too.
     */
    internal fun settle(end: WebTransportSessionEnd): Settled {
        while (true) {
            when (val now = state.load()) {
                is SessionState.Ended -> return Settled.Lost(now.end)
                SessionState.Pending, SessionState.NotEstablished, SessionState.Open, is SessionState.Draining ->
                    if (state.compareAndSet(now, SessionState.Ended(end))) {
                        if (now.isRunning() && wire.compareAndSet(WireEnd.Idle, WireEnd.Owed)) table.finishingBegan()
                        // draft-17 §6: every stream of the session is reset and stopped with WT_SESSION_GONE.
                        val open = streams.sessionGone(end)
                        // A running session the connection's end cut short is one its connection's close left unfinished.
                        if (now.isRunning() && end is WebTransportSessionEnd.ConnectionEnded) table.cutByConnection(id, open.ids)
                        tell { SessionEnded(it, end, open.streams, open.receiving) }
                        ended.complete(end)
                        leaveTable()
                        return Settled.Won
                    }
            }
        }
    }

    /**
     * [by] asked to drain: the first asker is the one [state] names. [state] moves before the waiters are woken, so a
     * caller that saw [awaitDrain] answer sees the drain there too. A pending session takes it when it opens.
     */
    internal fun drained(by: DrainBy) {
        if (firstDrain.compareAndSet(DrainAsk.NotYet, DrainAsk.By(by))) tell { SessionDraining(it, by) }
        drainOpen()
        val first = firstDrain.load()
        if (first is DrainAsk.By) drainSeen.complete(first.by)
    }

    /**
     * The CONNECT was answered with a 2xx: from here its CONNECT stream is read. A drain asked while it was pending
     * (a GOAWAY) shows at once.
     */
    internal fun opened() {
        // A stream held for this session (it arrived while the state was Pending) looks again at every change: the session being
        // Open is one, so a handler registered before the CONNECT was answered is not left waiting for a change that came before.
        if (state.compareAndSet(SessionState.Pending, SessionState.Open)) table.signal()
        // A drain may have been asked after the CAS above read Pending: firstDrain is set before drainOpen reads it, so
        // one of the two calls moves Open to Draining.
        drainOpen()
    }

    // Open becomes Draining once a drain was seen; any other state keeps what it has.
    private fun drainOpen() {
        when (val first = firstDrain.load()) {
            DrainAsk.NotYet -> Unit
            is DrainAsk.By -> state.compareAndSet(SessionState.Open, SessionState.Draining(first.by))
        }
    }

    /**
     * The CONNECT was refused: the session never was, and leaves the table. The capsules the client sent early are
     * never read: [connect] is finished, if not already, and stopped with `H3_NO_ERROR`, which discards them.
     */
    suspend fun notEstablished(connect: H3Stream) {
        state.compareAndSet(SessionState.Pending, SessionState.NotEstablished)
        table.remove(this, SessionLeft.NeverEstablished)
        refused.complete(Unit)
        connect.close()
    }

    /** The wire end of an ended session is done or abandoned: [WebTransportSessions.awaitNoneFinishing] no longer waits for it. */
    internal fun wireFinished() {
        if (wire.compareAndSet(WireEnd.Owed, WireEnd.Done)) table.finishingEnded()
    }

    /** Takes the session out of its connection's table. */
    internal fun leaveTable() = table.remove(this, SessionLeft.Ended)
}

// Whether an ended session still owes its CONNECT stream's wire an end. Only a session that ran owes one.
private sealed interface WireEnd {
    data object Idle : WireEnd

    data object Owed : WireEnd

    data object Done : WireEnd
}

private fun SessionState.isRunning(): Boolean =
    when (this) {
        SessionState.Open, is SessionState.Draining -> true
        SessionState.Pending, SessionState.NotEstablished, is SessionState.Ended -> false
    }

/** Whether a [WebTransportSessionCore.settle] set the end. */
internal sealed interface Settled {
    /** It did. */
    data object Won : Settled

    /** The session had ended already, as [end] says. */
    data class Lost(
        val end: WebTransportSessionEnd,
    ) : Settled
}

/** Whether anyone has asked to drain the session yet, and who asked first. */
private sealed interface DrainAsk {
    data object NotYet : DrainAsk

    class By(
        val by: DrainBy,
    ) : DrainAsk
}
