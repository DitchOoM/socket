@file:OptIn(ExperimentalAtomicApi::class, InternalQuicApi::class)

package com.ditchoom.http.h3.webtransport

import com.ditchoom.http.h3.H3Stream
import com.ditchoom.http.h3.Http3ErrorCode
import com.ditchoom.http.h3.Http3Violation
import com.ditchoom.http.h3.QuicLink
import com.ditchoom.http.h3.ResetWhy
import com.ditchoom.http.tell
import com.ditchoom.quic.InternalQuicApi
import com.ditchoom.quic.QuicLeft
import com.ditchoom.quic.QuicStreamId
import com.ditchoom.sansio.Where
import kotlinx.coroutines.CompletableDeferred
import kotlin.concurrent.atomics.AtomicInt
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.jvm.JvmInline

/** How many WebTransport sessions a connection carries at once. */
@JvmInline
internal value class WebTransportSessionLimit(
    val sessions: UInt,
) {
    companion object {
        /** draft-17 §5.1: without session flow control a connection carries one session. */
        val WithoutFlowControl: WebTransportSessionLimit = WebTransportSessionLimit(1u)
    }
}

/** What admitting a session answered. */
internal sealed interface SessionAdmit {
    /** [session] is in the table, [SessionState.Pending]. */
    class Admitted(
        val session: WebTransportSessionCore,
    ) : SessionAdmit

    /** The connection already carries as many sessions as its limit; nothing was added. */
    data object OverLimit : SessionAdmit

    /** The connection is ending: it winds its sessions down and takes no new one; nothing was added. */
    data object GoingAway : SessionAdmit
}

/** What looking a session up by its id answered. */
internal sealed interface SessionLookup {
    /** The live session, [session]. */
    class Found(
        val session: WebTransportSessionCore,
    ) : SessionLookup

    /** A session of that id left the table recently, as [left] says; a stream for it will never find it. */
    data class Gone(
        val left: SessionLeft,
    ) : SessionLookup

    /** No session of that id is known: not opened yet, or gone long enough ago to be forgotten. */
    data object NotFound : SessionLookup
}

/** How a session left its table. */
internal enum class SessionLeft {
    /** Its CONNECT was refused: it never was. */
    NeverEstablished,

    /** It ended. */
    Ended,
}

/**
 * The WebTransport sessions of one HTTP/3 connection, by session id (the CONNECT stream's id), and the [link] their
 * streams are opened on. Lock-free: the table is an immutable map swapped by compare-and-set, as sessions are few (one
 * under draft-17 without flow control). The ids of the last [RECENT_GONE] sessions to leave stay, as [SessionLookup.Gone],
 * so a stream that raced its session's end is told the session is gone at once instead of being held; older ones are
 * forgotten, so a connection's memory does not grow with the sessions it has carried.
 *
 * Every change is signalled to [watch]ers: a stream held for a session waits on the signal, not in a queue.
 */
internal class WebTransportSessions(
    private val limit: WebTransportSessionLimit,
    /** The connection the sessions' streams are opened on. */
    val link: QuicLink,
) {
    /** Which of the peer's streams may still turn out to be a session's. */
    val placed = PeerStreamsPlaced()

    private val table = AtomicReference(Table(Taking.Sessions, emptyMap()))
    private val changed = AtomicReference(CompletableDeferred<Unit>())
    private val finishing = AtomicInt(0)
    private val cut = AtomicReference<List<CutSession>>(emptyList())

    /** A running session the connection's end cut short, with the ids of the streams it had open then, or one that ended with [streams] not all delivered. */
    private class CutSession(
        val id: QuicStreamId,
        val streams: List<QuicStreamId>,
    )

    /**
     * The first violation a session's peer committed that is the whole connection's error, not the session's
     * (RFC 9114 §7.2: a frame that has no place on a stream). The connection is told ([WebTransportEndpoint.routeEscalations])
     * and closes with its code, which ends every session on it.
     */
    internal val escalated = CompletableDeferred<Http3Violation>()
    private val connectionError = AtomicReference<(suspend (Http3Violation) -> Unit)?>(null)

    /** The connection takes [handler] as what closes it when a session escalates; set once, as the connection starts. */
    internal fun onConnectionError(handler: suspend (Http3Violation) -> Unit) = connectionError.store(handler)

    /** A session's peer committed [violation], the connection's error: recorded, and the connection told. */
    internal suspend fun escalate(violation: Http3Violation) {
        if (escalated.complete(violation)) connectionError.load()?.invoke(violation)
    }

    /** The sessions, and whether one may still be added: one word, so nobody gets in beside a goodbye that has asked everybody. */
    private class Table(
        val taking: Taking,
        val slots: Map<Long, Slot>,
    )

    private enum class Taking {
        Sessions,

        /** The connection said goodbye. */
        NoMore,
    }

    private sealed interface Slot {
        class Live(
            val session: WebTransportSessionCore,
        ) : Slot

        class Gone(
            val left: SessionLeft,
        ) : Slot
    }

    /** How many sessions are in the table now. */
    val size: Int get() = live(table.load().slots)

    /** Adds a [SessionState.Pending] session for the CONNECT stream [id], unless the table is at its limit. */
    fun admit(id: QuicStreamId): SessionAdmit {
        while (true) {
            val now = table.load()
            if (now.taking == Taking.NoMore) return SessionAdmit.GoingAway
            if (live(now.slots).toUInt() >= limit.sessions) return SessionAdmit.OverLimit
            val session = WebTransportSessionCore(id, this)
            if (table.compareAndSet(now, Table(now.taking, now.slots + (id.id to Slot.Live(session))))) {
                signal()
                return SessionAdmit.Admitted(session)
            }
        }
    }

    /**
     * A server's admission of the CONNECT on [connect]: over the limit, the stream is reset with `H3_REQUEST_REJECTED`
     * (draft-17 §5.1), which tells the client no application saw the request and it may retry elsewhere.
     */
    suspend fun admitConnect(connect: H3Stream): SessionAdmit =
        when (val admitted = admit(connect.streamId)) {
            is SessionAdmit.Admitted -> admitted
            SessionAdmit.OverLimit -> {
                link.watch.tell {
                    SessionRefusedByUs(
                        Where.Stream(it, connect.streamId.id),
                        WebTransportServerRefusal.OverSessionLimit(limit.sessions),
                    )
                }
                connect.reset(Http3ErrorCode.REQUEST_REJECTED, ResetWhy.OverSessionLimit)
                admitted
            }
            // The connection said goodbye: this request came after it, so no application saw it and the peer may send it elsewhere.
            SessionAdmit.GoingAway -> {
                connect.reset(Http3ErrorCode.REQUEST_REJECTED, ResetWhy.RejectedAfterGoAway)
                admitted
            }
        }

    /**
     * Suspends until no session that has ended is still putting its end on its CONNECT stream's wire (its close
     * capsule, FIN or reset): a CONNECT sent while one is can reach the peer first, which still counts that session.
     */
    suspend fun awaitNoneFinishing() {
        while (true) {
            val next = watch()
            if (finishing.load() == 0) return
            next.await()
        }
    }

    /** How many ended sessions still owe their CONNECT stream's wire an end. */
    internal val finishingCount: Int get() = finishing.load()

    /** A running session ended and its wire end is owed. */
    internal fun finishingBegan() {
        finishing.addAndFetch(1).let { }
    }

    /** A session's wire end is done, or abandoned. */
    internal fun finishingEnded() {
        finishing.addAndFetch(-1).let { }
        signal()
    }

    /** Every session in the table is asked to wind down (WT_DRAIN_SESSION, once each); sessions may still be admitted. */
    fun askAll() {
        for (session in live()) session.askDrain()
    }

    /**
     * The connection has said goodbye: from now on no session is admitted, and every session in the table is asked to wind down
     * (WT_DRAIN_SESSION, once each). A session goes on until its app ends it, or the connection's close reaches its limit.
     */
    fun drainAll() {
        while (true) {
            val now = table.load()
            if (table.compareAndSet(now, Table(Taking.NoMore, now.slots))) break
        }
        askAll()
    }

    /** Suspends until no session is in the table: every one ended or was refused. Returns at once when none is. Gives way to cancellation. */
    suspend fun awaitNoneLive() {
        while (true) {
            val next = watch()
            if (live(table.load().slots) == 0) return
            next.await()
        }
    }

    /**
     * The session [id] left something undelivered, on [streams]: its connection ended under it with those open, or its graceful end came to its
     * limit before the peer had acknowledged them. The connection's report lists it.
     */
    internal fun leftUndelivered(
        id: QuicStreamId,
        streams: List<QuicStreamId>,
    ) {
        val one = CutSession(id, streams)
        while (true) {
            val seen = cut.load()
            if (cut.compareAndSet(seen, seen + one)) return
        }
    }

    /**
     * What the sessions of this connection left when it ended: those still running, those its end cut and those whose own end came before all was
     * delivered, each with the part of [left] on the streams it had open, in session-id order. The datagrams are the connection's, which on a connection
     * carrying sessions are the sessions'.
     */
    internal fun owed(left: QuicLeft): List<WebTransportSessionUnfinished> {
        val byStream = left.streams.associateBy { it.id.id }
        val all =
            cut.load().map { it.id to it.streams } +
                live()
                    .filter { it.state().let { s -> s === SessionState.Open || s === SessionState.Draining } }
                    .map { it.id to it.streams.liveIds() }
        return all
            .sortedBy { it.first.id }
            .map { (id, streams) ->
                WebTransportSessionUnfinished(WebTransportSessionId(id), streams.mapNotNull { byStream[it.id] })
            }
    }

    /** The sessions in the table now. */
    fun live(): List<WebTransportSessionCore> =
        table
            .load()
            .slots.values
            .mapNotNull { (it as? Slot.Live)?.session }

    /** The session whose CONNECT stream is [id], or whether one was and left. */
    fun find(id: QuicStreamId): SessionLookup =
        when (val slot = table.load().slots[id.id]) {
            null -> SessionLookup.NotFound
            is Slot.Live -> SessionLookup.Found(slot.session)
            is Slot.Gone -> SessionLookup.Gone(slot.left)
        }

    /**
     * The signal of the next change: completed once the table, or the state of a session in it, changes after this
     * call. Take it before looking, so a change between the look and the wait is not missed.
     */
    fun watch(): CompletableDeferred<Unit> = changed.load()

    /** Wakes every [watch]er: something they may wait on changed. Called once the change is visible. */
    fun signal() {
        changed.exchange(CompletableDeferred()).complete(Unit)
    }

    /** Takes [session] out of the table, as [left] says; it no longer counts against the limit. */
    internal fun remove(
        session: WebTransportSessionCore,
        left: SessionLeft,
    ) {
        while (true) {
            val now = table.load()
            val slot = now.slots[session.id.id]
            if (slot !is Slot.Live || slot.session !== session) return
            if (table.compareAndSet(now, Table(now.taking, forgetOldest(now.slots + (session.id.id to Slot.Gone(left)))))) {
                signal()
                return
            }
        }
    }

    private fun live(now: Map<Long, Slot>): Int = now.values.count { it is Slot.Live }

    // Keeps the RECENT_GONE most recent ids that left: a client opens its CONNECT streams in order, so the lowest is the
    // oldest.
    private fun forgetOldest(now: Map<Long, Slot>): Map<Long, Slot> {
        val gone = now.filterValues { it is Slot.Gone }.keys
        if (gone.size <= RECENT_GONE) return now
        return now - gone.sorted().take(gone.size - RECENT_GONE).toSet()
    }

    companion object {
        /** How many ended or refused session ids a table remembers. */
        const val RECENT_GONE: Int = 16
    }
}
