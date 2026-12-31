@file:OptIn(InternalIoApi::class, InternalSocketApi::class, ExperimentalAtomicApi::class)

package com.ditchoom.http.h3.webtransport

import com.ditchoom.http.h3.Http3ErrorCode
import com.ditchoom.http.h3.neverIntercepted
import com.ditchoom.io.Arrival
import com.ditchoom.io.Begins
import com.ditchoom.io.Deadline
import com.ditchoom.io.FinishAsked
import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.Offered
import com.ditchoom.io.SendAfterBlock
import com.ditchoom.io.StreamNotOpened
import com.ditchoom.io.StreamOpen
import com.ditchoom.io.Unclaimed
import com.ditchoom.io.WorkEnd
import com.ditchoom.io.sendAfter
import com.ditchoom.io.startOwed
import com.ditchoom.outcome.End
import com.ditchoom.quic.QuicStreamId
import com.ditchoom.transport.InternalSocketApi
import com.ditchoom.webtransport.WebTransportReceiveStream
import com.ditchoom.webtransport.WebTransportSendStream
import com.ditchoom.webtransport.WebTransportStream
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.selects.select
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.time.Duration

/** What taking a stream into a session came to. */
internal sealed interface StreamAdoption {
    /** The session tracks [stream] until both its directions are left or the session ends. */
    class Adopted(
        val stream: LiveStream,
    ) : StreamAdoption

    /** The session had ended, as [over] says: the stream was reset and stopped with `WT_SESSION_GONE`. */
    class SessionEnded(
        val over: SessionOver,
    ) : StreamAdoption
}

/**
 * A session's data streams, lock-free: the live ones (so the session's end reaches every one, draft-17 §6), and those the peer opened that
 * nobody accepted yet. Every change goes by compare-and-set; the end closes the set in one exchange, so a stream taken in after it is reset
 * by the taker, never missed.
 */
internal class WebTransportSessionStreams(
    private val session: WebTransportSessionCore,
) {
    private val live = AtomicReference<Live>(Live.Open(emptyList(), Taking.Streams))

    /** Those whose sending direction ends, until the peer has it whole. */
    internal val ending =
        EndsUnderWay<LiveStream> { asked, arrived ->
            session.table.link.connection
                .whenAcknowledged(asked.map { it.id }, Duration.ZERO) { owed -> arrived(asked.arrived(owed)) }
        }
    private val bidi = Unclaimed<Held<WebTransportStream>>()
    private val uni = Unclaimed<Held<WebTransportReceiveStream>>()

    private sealed interface Live {
        class Open(
            val streams: List<LiveStream>,
            val taking: Taking,
        ) : Live

        /** [unread]: the streams whose receiving direction was open at the end, which keep what QUIC holds until read or [sweep]. */
        class Closed(
            val over: SessionOver,
            val unread: List<LiveStream>,
        ) : Live
    }

    /** Whether a stream may still join the session. */
    private enum class Taking {
        Streams,

        /** The session is being ended in order: this side opens no stream, and one the peer opens is refused. */
        NoMore,
    }

    /** A stream the peer opened, [live], until the block that takes it ends. */
    private class Held<S>(
        val stream: S,
        private val live: LiveStream,
        private val finishAsked: () -> FinishAsked,
    ) {
        /** The block ended, and its sending direction is to go as this says; what is not a finish is done already. */
        val done = CompletableDeferred<SendAfterBlock>()

        /** The block that had the stream ended, as [how] says: a cut or a reset is done before anyone else hears of it, the session's end too. */
        fun ended(how: WorkEnd) {
            val send = how.sendAfter(finishAsked())
            when (send) {
                // Before [done] tells who completes the stream, so a session that ends in order meanwhile waits for it.
                SendAfterBlock.Finish, SendAfterBlock.Reset -> live.endBegins()
                SendAfterBlock.Cut -> Unit
            }
            when (send) {
                SendAfterBlock.Finish ->
                    when (how) {
                        // The peer's direction is stopped as the stream's handler returns, with no error.
                        WorkEnd.Returned -> Unit
                        is WorkEnd.Cancelled, WorkEnd.NeverRan -> live.stopUnread(Http3ErrorCode.REQUEST_CANCELLED)
                        is WorkEnd.Threw -> live.stopUnread(Http3ErrorCode.INTERNAL_ERROR)
                    }
                SendAfterBlock.Reset -> live.abandonUnfinished(Http3ErrorCode.REQUEST_CANCELLED)
                SendAfterBlock.Cut -> live.cut(Http3ErrorCode.INTERNAL_ERROR)
            }
            done.complete(send)
        }
    }

    /**
     * Completed once the session has ended and no stream of it has anything left to read: each was read to its end or stopped, by its reader or by
     * [sweep]. What QUIC held when the session ended is the app's until then, so whoever owns the connection waits for this before it closes it.
     */
    internal val allRead = CompletableDeferred<Unit>()

    /** The ids of the streams of the session that have a direction open now. */
    fun liveIds(): List<QuicStreamId> =
        when (val now = live.load()) {
            is Live.Open -> now.streams.map { it.id }
            is Live.Closed -> emptyList()
        }

    /** How many streams of the session have a direction open. */
    val liveCount: Int
        get() =
            when (val now = live.load()) {
                is Live.Open -> now.streams.size
                is Live.Closed -> 0
            }

    /** Tracks [raw] from now on, unless the session ended first. */
    fun adopt(raw: RawStream): StreamAdoption {
        val stream = LiveStream(session, raw)
        while (true) {
            when (val now = live.load()) {
                is Live.Closed -> {
                    stream.abandon(WebTransportWire.WT_SESSION_GONE)
                    return StreamAdoption.SessionEnded(now.over)
                }
                is Live.Open ->
                    when (now.taking) {
                        Taking.NoMore -> {
                            stream.abandon(WebTransportWire.WT_SESSION_GONE)
                            return StreamAdoption.SessionEnded(SessionOver.WeClosedClean)
                        }
                        Taking.Streams ->
                            if (live.compareAndSet(now, Live.Open(now.streams + stream, now.taking))) return StreamAdoption.Adopted(stream)
                    }
            }
        }
    }

    /** [stream] left both directions: the session no longer tracks it. */
    fun forget(stream: LiveStream) {
        while (true) {
            val now = live.load()
            if (now !is Live.Open) return
            if (live.compareAndSet(now, Live.Open(now.streams.filterNot { it === stream }, now.taking))) return
        }
    }

    /** The session is being ended in order: no stream joins it from now on. Those it has go on until its end. */
    fun takeNoMore() {
        while (true) {
            when (val now = live.load()) {
                is Live.Closed -> return
                is Live.Open -> if (live.compareAndSet(now, Live.Open(now.streams, Taking.NoMore))) return
            }
        }
    }

    /** Runs [refused] with the end the session is about to have, once it takes no more streams. */
    private inline fun ifTakingNoMore(refused: (SessionOver) -> Unit) {
        when (val now = live.load()) {
            is Live.Closed -> refused(now.over)
            is Live.Open ->
                when (now.taking) {
                    Taking.NoMore -> refused(SessionOver.WeClosedClean)
                    Taking.Streams -> Unit
                }
        }
    }

    /**
     * The session is [over]: every live stream is reset and stopped with `WT_SESSION_GONE`, and no stream comes to an accepter after those
     * that wait. Answers how many streams it found open, and how many of those with a receiving direction open; none when an end was seen before.
     */
    fun sessionGone(over: SessionOver): StreamsAtEnd {
        while (true) {
            when (val was = live.load()) {
                is Live.Open -> {
                    val receiving = was.streams.filter { it.isOpen(LiveStream.RECEIVE) }
                    if (!live.compareAndSet(was, Live.Closed(over, receiving))) continue
                    was.streams.forEach { it.sessionEnded(WebTransportWire.WT_SESSION_GONE) }
                    bidi.close()
                    uni.close()
                    receiveLeft()
                    return StreamsAtEnd(was.streams.size, receiving.size, was.streams.map { it.id })
                }
                is Live.Closed -> return StreamsAtEnd(0, 0, emptyList())
            }
        }
    }

    /** A receiving direction was left, or the session ended: when that was the last one open of an ended session, [allRead]. */
    fun receiveLeft() {
        when (val now = live.load()) {
            is Live.Open -> Unit
            is Live.Closed -> if (now.unread.none { it.isOpen(LiveStream.RECEIVE) }) allRead.complete(Unit)
        }
    }

    /** What a session's end found among its streams: [streams] open, [receiving] of them with the receiving direction open. */
    class StreamsAtEnd(
        val streams: Int,
        val receiving: Int,
        /** The ids of the [streams] found open. */
        val ids: List<QuicStreamId>,
    )

    /**
     * The app is done with the session (its block returned): the streams that kept what QUIC held for them, for a read that
     * never came, are stopped with `WT_SESSION_GONE`, so their memory and their share of the connection's flow-control window go back.
     */
    fun sweep() {
        val now = live.load()
        if (now !is Live.Closed) return
        val stopped = now.unread.filter { it.stopUnread(WebTransportWire.WT_SESSION_GONE) }
        if (stopped.isNotEmpty()) session.tell { StreamsLeftUnread(it, stopped.size, stopped.map { stream -> stream.id }) }
    }

    /**
     * Holds the peer's stream [raw] for the session's accepters, in the caller's coroutine (the stream's routing handler, whose return
     * completes the stream), until the block that took it ended. The session's end resets what this side sends on it; what the peer sent before
     * is there for the block, or for one that takes the stream yet, until the app is done with the session ([sweep]). [placed] is told once the
     * accepters have the stream before them.
     */
    suspend fun incoming(
        raw: RawStream,
        placed: () -> Unit = {},
    ) {
        val stream =
            when (val adopted = adopt(raw)) {
                is StreamAdoption.SessionEnded -> return
                is StreamAdoption.Adopted -> adopted.stream
            }
        try {
            when (raw) {
                is RawStream.Both -> {
                    val send = SessionSendStream(raw.send.seam, stream, HeaderDue.Clear)
                    val held =
                        Held<WebTransportStream>(
                            SessionStream(send, SessionReceiveStream(raw.receive.seam, stream)),
                            stream,
                        ) { send.finishAsked() }
                    // After the session's end, seen since the stream was adopted, nobody takes it: it was reset with the rest.
                    if (bidi.offer(held).also { placed() } == Offered.Kept &&
                        awaitBlock(held) == SendAfterBlock.Finish
                    ) {
                        send.flush(Http3ErrorCode.INTERNAL_ERROR)
                    }
                }
                is RawStream.ReceiveOnly -> {
                    val held = Held<WebTransportReceiveStream>(SessionReceiveStream(raw.receive.seam, stream), stream) { FinishAsked.No }
                    if (uni.offer(held).also { placed() } == Offered.Kept) awaitBlock(held).let { }
                }
                // A stream the peer opened always has a receiving direction (H3Stream.incoming makes no other).
                is RawStream.SendOnly -> Unit
            }
        } finally {
            // The core completes the stream once its handler returns.
            stream.left(LiveStream.SEND or LiveStream.RECEIVE)
        }
    }

    /** Waits for the end of the block that takes [held], or until the ended session has nothing left that anyone could read. */
    private suspend fun awaitBlock(held: Held<*>): SendAfterBlock =
        select {
            held.done.onAwait { it }
            // What a returned block wrote last leaves still, unless the session's end reset it.
            allRead.onAwait { SendAfterBlock.Finish }
        }

    /** Runs [each] for every bidirectional stream the peer opens until the session ends, and answers how it ended. */
    suspend fun acceptEach(each: suspend (Arrival<WebTransportStream>) -> Unit): End = accepting(bidi, each)

    /** Runs [each] for every unidirectional stream the peer opens until the session ends, and answers how it ended. */
    suspend fun acceptUniEach(each: suspend (Arrival<WebTransportReceiveStream>) -> Unit): End = accepting(uni, each)

    // Each stream's block runs on its own coroutine; the stream is released when it ends, and [incoming] does it by how it ended. The loop
    // ends with the session. A stream stays in the queue until this takes it, and from then on its block begins, also when this is cancelled
    // meanwhile: so it is always released.
    private suspend fun <S> accepting(
        from: Unclaimed<Held<S>>,
        each: suspend (Arrival<S>) -> Unit,
    ): End {
        coroutineScope {
            while (true) {
                val held = from.next(got = { it }, over = { return@coroutineScope })
                startOwed(begins = Begins.Always, work = { each(Arrival.Confirmed(held.stream)) }) { how -> held.ended(how) }
            }
        }
        return session.awaitEnd()
    }

    /** Opens a bidirectional stream whose first send carries the `WT_STREAM` signal and the session id (draft-17 §4.3). */
    suspend fun openBidi(wait: Deadline): StreamOpen<WebTransportStream> {
        session.ifEnded { return sessionEnded(it) }
        ifTakingNoMore { return sessionEnded(it) }
        return when (val opened = session.table.link.openRawStream(wait)) {
            is StreamOpen.Opened -> {
                val quic = opened.stream
                started(RawStream.Both(quic.send, quic.receive)) {
                    SessionStream(
                        SessionSendStream(quic.send.seam, it, owed(WebTransportWire.WT_BIDI_STREAM_SIGNAL)),
                        SessionReceiveStream(quic.receive.seam, it),
                    )
                }
            }
            is StreamNotOpened -> notOpened(opened)
        }
    }

    /** Opens a unidirectional stream whose first send carries its type, 0x54, and the session id (draft-17 §4.2). */
    suspend fun openUni(wait: Deadline): StreamOpen<WebTransportSendStream> {
        session.ifEnded { return sessionEnded(it) }
        ifTakingNoMore { return sessionEnded(it) }
        return when (val opened = session.table.link.openRawSendStream(wait)) {
            is StreamOpen.Opened -> {
                val quic = opened.stream
                started(RawStream.SendOnly(quic)) { SessionSendStream(quic.seam, it, owed(WebTransportWire.WT_UNI_STREAM_TYPE)) }
            }
            is StreamNotOpened -> notOpened(opened)
        }
    }

    private fun owed(type: Long): HeaderDue.Owed = HeaderDue.Owed(type, session.id.id)

    // Nothing is sent at the open: the stream's header goes in front of its first value, so the peer learns of the stream
    // with the first bytes the application sends.
    private inline fun <S> started(
        raw: RawStream,
        wrap: (LiveStream) -> S,
    ): StreamOpen<S> =
        when (val adopted = adopt(raw)) {
            is StreamAdoption.Adopted -> StreamOpen.Opened(wrap(adopted.stream))
            is StreamAdoption.SessionEnded -> sessionEnded(adopted.over)
        }

    private fun sessionEnded(over: SessionOver): StreamNotOpened = StreamNotOpened.ConnectionEnded(over.end)

    private suspend fun notOpened(why: StreamNotOpened): StreamNotOpened =
        when (why) {
            is StreamNotOpened.ConnectionEnded -> StreamNotOpened.ConnectionEnded(session.awaitEnd())
            StreamNotOpened.DeadlinePassed -> why
            is StreamNotOpened.Intercepted -> neverIntercepted()
        }
}
