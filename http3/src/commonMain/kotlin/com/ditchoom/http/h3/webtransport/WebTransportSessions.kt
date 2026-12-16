@file:OptIn(ExperimentalAtomicApi::class)

package com.ditchoom.http.h3.webtransport

import com.ditchoom.http.h3.H3Stream
import com.ditchoom.http.h3.Http3ErrorCode
import com.ditchoom.http.h3.Http3Violation
import com.ditchoom.http.h3.QuicLink
import com.ditchoom.http.h3.ResetWhy
import com.ditchoom.http.h3.tell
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
    private val slots = AtomicReference<Map<Long, Slot>>(emptyMap())
    private val changed = AtomicReference(CompletableDeferred<Unit>())
    private val finishing = AtomicInt(0)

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

    private sealed interface Slot {
        class Live(
            val session: WebTransportSessionCore,
        ) : Slot

        class Gone(
            val left: SessionLeft,
        ) : Slot
    }

    /** How many sessions are in the table now. */
    val size: Int get() = live(slots.load())

    /** Adds a [SessionState.Pending] session for the CONNECT stream [id], unless the table is at its limit. */
    fun admit(id: QuicStreamId): SessionAdmit {
        while (true) {
            val now = slots.load()
            if (live(now).toUInt() >= limit.sessions) return SessionAdmit.OverLimit
            val session = WebTransportSessionCore(id, this)
            if (slots.compareAndSet(now, now + (id.id to Slot.Live(session)))) {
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
        finishing.addAndFetch(1)
    }

    /** A session's wire end is done, or abandoned. */
    internal fun finishingEnded() {
        finishing.addAndFetch(-1)
        signal()
    }

    /** The sessions in the table now. */
    fun live(): List<WebTransportSessionCore> = slots.load().values.mapNotNull { (it as? Slot.Live)?.session }

    /** The session whose CONNECT stream is [id], or whether one was and left. */
    fun find(id: QuicStreamId): SessionLookup =
        when (val slot = slots.load()[id.id]) {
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
            val now = slots.load()
            val slot = now[session.id.id]
            if (slot !is Slot.Live || slot.session !== session) return
            if (slots.compareAndSet(now, forgetOldest(now + (session.id.id to Slot.Gone(left))))) {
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
