package com.ditchoom.http.h3.webtransport

import com.ditchoom.http.h3.QuicLink
import com.ditchoom.quic.InternalQuicApi
import com.ditchoom.quic.QuicStreamId
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update

/**
 * Which of the peer's streams of one connection HTTP/3 has not placed yet: their first bytes, which say what a stream is and which session it is of,
 * are read by a coroutine of its own for each stream, so a session's close, on its CONNECT stream, can be read before them though it was sent after them.
 *
 * Any thread: the state is immutable and swapped by compare-and-set.
 */
internal class PeerStreamsPlaced {
    /** What HTTP/3 knows of a stream that has no place yet. */
    private sealed interface Look {
        val stream: QuicStreamId

        /** Its first bytes are not read: it may be any session's. */
        class Unread(
            override val stream: QuicStreamId,
        ) : Look

        /** It waits for [session], which is not there or not answered yet. */
        class HeldFor(
            override val stream: QuicStreamId,
            val session: QuicStreamId,
        ) : Look
    }

    /** [begun] streams were handed to HTTP/3, and [looks] are those it has not placed. */
    private class State(
        val begun: Long,
        val looks: List<Look>,
    ) {
        /** The streams that may still turn out to be [session]'s. */
        fun mayBeOf(session: QuicStreamId): List<QuicStreamId> =
            looks
                .filter {
                    when (it) {
                        is Look.Unread -> true
                        is Look.HeldFor -> it.session == session
                    }
                }.map { it.stream }
    }

    private val state = MutableStateFlow(State(0L, emptyList()))

    /** HTTP/3 has the stream [id] and begins to look at what it is. */
    fun begins(id: QuicStreamId) = state.update { State(it.begun + 1, it.looks + Look.Unread(id)) }

    /** The stream [id] is [session]'s, and waits for it. */
    fun heldFor(
        id: QuicStreamId,
        session: QuicStreamId,
    ) = state.update { State(it.begun, it.looks.filterNot { look -> look.stream == id } + Look.HeldFor(id, session)) }

    /** The stream [id] has its place: it is in its session's queue, HTTP/3's own, or refused. Said again, it changes nothing. */
    fun placed(id: QuicStreamId) =
        state.update { now -> if (now.looks.any { it.stream == id }) State(now.begun, now.looks.filterNot { it.stream == id }) else now }

    /** Suspends until every stream of [session] whose datagrams [link]'s connection had taken in before this call has its place. */
    @OptIn(InternalQuicApi::class)
    suspend fun awaitThoseHere(
        link: QuicLink,
        session: QuicStreamId,
    ) {
        val opened = CompletableDeferred<Long>()
        link.connection.peerStreamsSoFar { opened.complete(it).let { } }
        val here = opened.await()
        val unplaced = state.first { it.begun >= here }.mayBeOf(session)
        if (unplaced.isEmpty()) return
        state.first { now -> now.mayBeOf(session).none { it in unplaced } }.let { }
    }
}
