@file:OptIn(ExperimentalAtomicApi::class, InternalQuicApi::class, ExperimentalSansIoApi::class, InternalIoApi::class)

package com.ditchoom.http.h3.webtransport

import com.ditchoom.http.h3.H3Stream
import com.ditchoom.http.tell
import com.ditchoom.io.Begins
import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.startOwed
import com.ditchoom.outcome.End
import com.ditchoom.outcome.Outcome
import com.ditchoom.quic.InternalQuicApi
import com.ditchoom.quic.QuicStreamId
import com.ditchoom.quic.WaitEnd
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.Where
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.selects.select
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.time.Duration

/**
 * One WebTransport session's state, shared lock-free between its owner coroutine (the CONNECT stream's handler, which
 * reads capsules and writes them) and callers on any thread. Every transition is a compare-and-set on [state]; the end
 * is set once, before anything acts on it, so every later call answers it.
 */
internal class WebTransportSessionCore(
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
    internal val ended = CompletableDeferred<SessionOver>()

    /** Completed when the CONNECT was refused or could not be answered: the session never was. */
    internal val refused = CompletableDeferred<Unit>()

    /** Completed once this side asks to drain; the owner writes WT_DRAIN_SESSION for it once. */
    internal val drainAsked = CompletableDeferred<Unit>()

    /** Whether anyone asked to drain: set before [drainSeen] completes. */
    private val firstDrain = AtomicReference<DrainAsk>(DrainAsk.NotYet)

    /** Completed once anyone asked to drain and [state] shows it. */
    private val drainSeen = CompletableDeferred<Unit>()

    /** Completed by the owner once what the end owes the CONNECT stream was written, or could not be. */
    internal val closeSent = CompletableDeferred<Unit>()

    /** The end in order this side asked for first: whoever asks later waits for that one. */
    private val goodbye = AtomicReference<Goodbye>(Goodbye.NotAsked)

    /** Where the session is now. */
    fun state(): SessionState = state.load()

    /** Runs [ended] with the session's end when it has one. */
    inline fun ifEnded(ended: (SessionOver) -> Unit) {
        when (val now = state()) {
            is SessionState.Ended -> ended(now.over)
            SessionState.Pending, SessionState.NotEstablished, SessionState.Open, SessionState.Draining -> Unit
        }
    }

    /** Suspends until the session has ended, and answers how. */
    suspend fun awaitEnd(): End = awaitOver().end

    /** [awaitEnd], with what the end is to the session's owner. */
    suspend fun awaitOver(): SessionOver = ended.await()

    /** Suspends until either side asks to drain, or the session ends first, which is the failure. */
    suspend fun awaitDrain(): Outcome<Unit, End> =
        select {
            drainSeen.onAwait { Outcome.Ok }
            ended.onAwait { Outcome.failed(it.end) }
        }

    /**
     * The app's own close, with [code] and [reason], unless the session has ended or is being ended in order already: answers what it ended as, once
     * the peer has what was finished ([endInOrder], [within] the limit) and QUIC took the capsule or refused it.
     */
    suspend fun close(
        code: UInt,
        reason: String,
        within: Duration,
    ): SessionOver {
        endInOrder(SessionOver.weClosed(code, reason), within)
        return awaitOver()
    }

    /** The app's own end at once, with [code] and [reason], unless the session has ended: what is on its way is lost. */
    suspend fun abort(
        code: UInt,
        reason: String,
    ) = endedBy(SessionOver.weClosed(code, reason)).let { }

    /** What a report calls this session: its connection's session, and its own stream there. */
    fun name(): Where.Link = Where.Link("webtransport#${table.link.connection.identity.session.hex}/${id.id}")

    /** Ends the session in order with nothing to say, unless it has ended: the end of its block. */
    suspend fun finish(within: Duration) = endInOrder(SessionOver.WeClosedClean, within)

    /**
     * Ends the session as [over], once the peer has what this side finished, at the latest after [within], which is for the close itself too. The
     * first of several says how it ends and when, and the others wait for it. A cancelled caller goes at once, and the end goes on without
     * it, by the same limit. What the session's streams still hold that nobody read goes back.
     */
    private suspend fun endInOrder(
        over: SessionOver,
        within: Duration,
    ) {
        val asked = Goodbye.Asked(over, WaitEnd.of(within, table.link.clock))
        if (!goodbye.compareAndSet(Goodbye.NotAsked, asked)) {
            awaitEnd().let { }
            return closeSent.await()
        }
        try {
            endedBy(delivered(asked)).let { }
        } catch (cancelled: CancellationException) {
            ifEnded { throw cancelled }
            CoroutineScope(SupervisorJob() + table.link.endWork).startOwed(
                begins = Begins.Always,
                work = { endedBy(delivered(asked)).let { } },
            ) { } // Nobody waits for it.
            throw cancelled
        }
    }

    /**
     * Lets what this side finished on the session's streams arrive: no stream joins from now on, and this returns once the peer has acknowledged
     * every finished stream, its end included, the session ended, or the time is up; what is not acknowledged then is reset, and
     * told ([WebTransportSessions.leftUndelivered]). A stream nobody finished is not waited for: it ends with the session, as one a QUIC connection's
     * block leaves open does with the connection. Answers the end to [settle] with: the one [asked] for, or the same as one that left something.
     */
    private suspend fun delivered(asked: Goodbye.Asked): SessionOver {
        streams.takeNoMore()
        while (true) {
            ifEnded { return asked.over }
            val waited = streams.ending.all()
            if (waited.isEmpty()) return asked.over
            when (val heard = acknowledged(waited, asked.until.left(table.link.clock))) {
                Acknowledged.SessionEnded -> return asked.over
                is Acknowledged.But -> {
                    val left = waited.filter { it.id in heard.owed }
                    waited.arrived(heard.owed).forEach { it.arrived() }
                    streams.ending.remove(waited)
                    if (left.isEmpty()) continue // A stream may have been finished meanwhile.
                    left.forEach { it.cutUndelivered(WebTransportWire.WT_SESSION_GONE) }
                    table.leftUndelivered(id, left.map { it.id })
                    return asked.over.atLimit()
                }
            }
        }
    }

    private suspend fun acknowledged(
        waited: List<LiveStream>,
        within: Duration,
    ): Acknowledged {
        val answer = CompletableDeferred<List<QuicStreamId>>()
        table.link.connection.whenAcknowledged(waited.map { it.id }, within) { answer.complete(it).let { } }
        return select {
            answer.onAwait { Acknowledged.But(it) }
            ended.onAwait { Acknowledged.SessionEnded }
        }
    }

    /** What is left of the limit of an end in order, for what comes after it (the close itself, the connection's end); [otherwise] without one. */
    fun goodbyeWithin(otherwise: Duration): Duration =
        when (val asked = goodbye.load()) {
            Goodbye.NotAsked -> otherwise
            is Goodbye.Asked -> minOf(asked.until.left(table.link.clock), otherwise)
        }

    /** Closes the session at once, with nothing to say, and answers whether that ended it: what is on its way then is lost. */
    suspend fun closeNow(): Settled = endedBy(SessionOver.WeClosedClean)

    /** Ends the session because the app's block threw [thrown]: a reset and no close. */
    suspend fun cut(thrown: Throwable) {
        endedBy(SessionOver.threw(thrown)).let { }
    }

    private suspend fun endedBy(over: SessionOver): Settled {
        try {
            return settle(over).also {
                when (it) {
                    Settled.Won -> closeSent.await()
                    is Settled.Lost -> Unit
                }
            }
        } finally {
            // Also when the caller is cancelled while it waits: the session has ended by then, so nothing more is read.
            streams.sweep()
        }
    }

    /**
     * Suspends until the ended session needs its connection no more: its end is on the wire, and what its streams hold was read or given back.
     * A connection closed before that would tell the peer of its own end and not of the session's.
     */
    suspend fun awaitLeft() {
        closeSent.await()
        streams.allRead.await()
    }

    /**
     * Asks the peer to wind the session down (WT_DRAIN_SESSION, sent once); the session stays usable. A second ask is
     * answered as the first was even if the session has ended since: that is this side's own history, so it does
     * not depend on whether the peer's close overtook the call.
     */
    fun askDrain(): Outcome<Unit, End> {
        if (drainAsked.isCompleted) return Outcome.Ok
        ifEnded { return Outcome.failed(it.end) }
        if (drainAsked.complete(Unit)) drained(DrainBy.Local)
        return Outcome.Ok
    }

    /** The peer's GOAWAY: the connection is going away, so the session should be wound down. */
    fun connectionGoingAway() = drained(DrainBy.PeerConnection)

    /**
     * Ends the session as [over] says unless it has ended already, and takes it out of the table: an ended session no
     * longer counts against the connection's limit, so a peer that saw it end may open the next at once. The end is in
     * [state] before [ended] completes, so a caller that saw [ended] sees it there too.
     */
    internal fun settle(over: SessionOver): Settled {
        while (true) {
            when (val now = state.load()) {
                is SessionState.Ended -> return Settled.Lost(now.over)
                SessionState.Pending, SessionState.NotEstablished, SessionState.Open, SessionState.Draining ->
                    if (state.compareAndSet(now, SessionState.Ended(over))) {
                        if (now.isRunning() && wire.compareAndSet(WireEnd.Idle, WireEnd.Owed)) table.finishingBegan()
                        // draft-17 §6: every stream of the session is reset and stopped with WT_SESSION_GONE.
                        val open = streams.sessionGone(over)
                        // A running session the connection's end cut short is one its connection's close left unfinished.
                        if (now.isRunning() && over.owes === ConnectOwes.Nothing) table.leftUndelivered(id, open.ids)
                        tell { SessionEnded(it, over.end, open.streams, open.receiving) }
                        ended.complete(over)
                        leaveTable()
                        return Settled.Won
                    }
            }
        }
    }

    /**
     * [by] asked to drain: the observer is told of the first who does. [state] moves before the waiters are woken, so a
     * caller that saw [awaitDrain] answer sees the drain there too. A pending session takes it when it opens.
     */
    internal fun drained(by: DrainBy) {
        if (firstDrain.compareAndSet(DrainAsk.NotYet, DrainAsk.Asked)) tell { SessionDraining(it, by) }
        drainOpen()
        drainSeen.complete(Unit)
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
        when (firstDrain.load()) {
            DrainAsk.NotYet -> Unit
            DrainAsk.Asked -> state.compareAndSet(SessionState.Open, SessionState.Draining).let { }
        }
    }

    /**
     * The CONNECT was refused: the session never was, and leaves the table. The capsules the client sent early are
     * never read: [connect] is finished, if not already, and stopped with `H3_NO_ERROR`, which discards them.
     */
    suspend fun notEstablished(connect: H3Stream) {
        state.compareAndSet(SessionState.Pending, SessionState.NotEstablished).let { }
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

/** Whether this side asked for the session to end in order. */
private sealed interface Goodbye {
    data object NotAsked : Goodbye

    /** To end as [over], and all of it by [until]. */
    class Asked(
        val over: SessionOver,
        val until: WaitEnd,
    ) : Goodbye
}

/** Of these streams, those that are not among the [owed]: the peer has them whole. */
internal fun List<LiveStream>.arrived(owed: List<QuicStreamId>): Set<LiveStream> {
    val left = owed.toSet()
    return filterTo(HashSet()) { it.id !in left }
}

/** What came of waiting for acknowledgements. */
private sealed interface Acknowledged {
    /** All was, but what is [owed]. */
    class But(
        val owed: List<QuicStreamId>,
    ) : Acknowledged

    /** The session ended first. */
    data object SessionEnded : Acknowledged
}

// Whether an ended session still owes its CONNECT stream's wire an end. Only a session that ran owes one.
private sealed interface WireEnd {
    data object Idle : WireEnd

    data object Owed : WireEnd

    data object Done : WireEnd
}

private fun SessionState.isRunning(): Boolean =
    when (this) {
        SessionState.Open, SessionState.Draining -> true
        SessionState.Pending, SessionState.NotEstablished, is SessionState.Ended -> false
    }

/** Whether a [WebTransportSessionCore.settle] set the end. */
internal sealed interface Settled {
    /** It did. */
    data object Won : Settled

    /** The session had ended already, as [over] says. */
    class Lost(
        val over: SessionOver,
    ) : Settled
}

/** Whether anyone has asked to drain the session yet. */
private sealed interface DrainAsk {
    data object NotYet : DrainAsk

    data object Asked : DrainAsk
}
