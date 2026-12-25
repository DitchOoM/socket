@file:OptIn(ExperimentalAtomicApi::class)

package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.codec.Encoder
import com.ditchoom.outcome.DeadlinePassed
import com.ditchoom.outcome.End
import com.ditchoom.outcome.TooLarge
import com.ditchoom.quic.AbortWhy
import com.ditchoom.quic.Gone
import com.ditchoom.quic.NeverThis
import com.ditchoom.quic.QuicCloseCircumstance
import com.ditchoom.quic.QuicStreamSide
import com.ditchoom.quic.SendEnd
import com.ditchoom.quic.StreamRoom
import com.ditchoom.quic.StreamWrite
import com.ditchoom.quic.quiche.core.stream.WriteEnd
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlin.concurrent.atomics.ExperimentalAtomicApi

/** Where a caller's sending on a public stream stands: a failure that ended it is what every later call answers. */
internal sealed interface Verdict {
    data object Writing : Verdict

    /** This side reset it with [end]'s code; a write still answers as the outbox does. */
    class Reset(
        val end: End.WeReset,
    ) : Verdict

    class Failed(
        val why: StreamWrite.NotWritten,
    ) : Verdict
}

/** Where sending stands once a link has the stream: the direction is over for its callers. */
internal val LINKED = Verdict.Failed(Gone.Finished)

/** As the sender: all of [value] queued, and our FIN taken when [end] asks for it; inline, so it runs in its caller's one frame. */
internal suspend inline fun <T> CoreSendStream.placed(
    value: T,
    encoder: Encoder<T>,
    end: SendEnd,
    until: CallEnd,
): StreamWrite {
    when (val now = verdict()) {
        is Verdict.Failed -> return now.why
        is Verdict.Writing, is Verdict.Reset -> currentCoroutineContext().ensureActive()
    }
    return when (val sent = outbox.placeWaiting(value, encoder, end.writeEnd(), until)) {
        is ValueWritten.Taken -> if (end == SendEnd.Finish) finished(until) else StreamWrite.Written
        is ValueWritten.TooLarge -> NeverThis.TooLarge(sent.needed.bytes, VALUE_MAX_BYTES.bytes)
        is ValueWritten.DeadlinePassed -> passed(0)
        is ValueWritten.Over -> notWritten(sent.why, 0)
    }
}

/**
 * As the sender: queues all of [bytes] from their index [first], waiting for room as it must; with [WriteEnd.Finish]
 * our FIN goes in the step that queues their last. The outbox's count stood at [start] when the write began, so what
 * it counts since is how far the write got. Inline, so it runs in its caller's one frame.
 */
internal suspend inline fun CoreSendStream.queued(
    bytes: ReadBuffer,
    first: Int,
    start: Long,
    end: WriteEnd,
    until: CallEnd,
): StreamWrite {
    when (val now = verdict()) {
        is Verdict.Failed -> return now.why
        is Verdict.Writing, is Verdict.Reset -> Unit
    }
    while (true) {
        when (val sent = outbox.queue(bytes, first + taken(start), end)) {
            is Queued.All -> return StreamWrite.Written
            is Queued.Ended -> return over(sent.why(), taken(start))
            is Queued.Part -> {
                if (taken(start) > 0) until.partQueued()
                when (val room = outbox.awaitRoomOrFinish(bytes, first + taken(start), taken(start), end, until)) {
                    is StreamRoom.Room -> until.tookSome(outbox.gate.clocks)
                    is StreamRoom.DeadlinePassed -> return passed(taken(start))
                    is Gone.Over -> return over(room, taken(start))
                }
            }
        }
    }
}

/**
 * As the sender, inside a write that queued [taken] bytes so far: [awaitRoom]; a caller that leaves it without an answer
 * (cancelled) with part of its message queued ([taken] more than zero) has the rest of the message queued past the bound
 * on its way out, so the peer reads the whole message and the stream stays as it was. Earlier writes that returned are not
 * touched. A write that queued nothing leaves nothing behind.
 */
internal suspend fun SendOutbox.awaitRoomOrFinish(
    bytes: ReadBuffer,
    at: Int,
    taken: Int,
    end: WriteEnd,
    until: CallEnd,
): StreamRoom {
    var answered = false
    try {
        return awaitRoom(until).also { answered = true }
    } finally {
        if (!answered && taken > 0) queueRest(bytes, at, end)
    }
}

/** The bytes this sender's write queued since the outbox's count stood at [start]. */
internal fun CoreSendStream.taken(start: Long): Int = (outbox.queuedEver() - start).toInt()

/** As the sender: our FIN asked for, unless a failure ended the direction. */
internal fun CoreSendStream.endAsked(): StreamWrite =
    when (val now = verdict()) {
        is Verdict.Failed -> now.why
        is Verdict.Writing, is Verdict.Reset -> finAsked()
    }

/** As the sender: asks for our FIN, if it was not asked for, and waits until quiche took it; inline, so it runs in its caller's one frame. */
internal suspend inline fun CoreSendStream.finished(until: CallEnd): StreamWrite {
    val asked = finAsked()
    return if (asked === StreamWrite.Written) finTaken(outbox.awaitFinTaken(until.partQueued())) else asked
}

internal fun CoreSendStream.finAsked(): StreamWrite =
    when (val asked = outbox.finishAsked()) {
        is Queued.All, is Queued.FinishedHere -> StreamWrite.Written
        is OutboxState.Closing -> notWritten(asked.why, 0)
        is OutboxState.Over -> notWritten(asked.why, 0)
    }

internal fun CoreSendStream.finTaken(taken: StreamRoom): StreamWrite =
    when (taken) {
        is StreamRoom.Room -> StreamWrite.Written
        is StreamRoom.DeadlinePassed -> cut(0)
        is Gone.Finished -> StreamWrite.Written
        is Gone.PeerStopped, is Gone.ConnectionEnded -> notWritten(taken, 0)
    }

/** The deadline passed with [taken] bytes of the message queued: with none of it out the stream goes on, else it is [cut]. */
internal fun CoreSendStream.passed(taken: Int): StreamWrite.NotWritten = if (taken == 0) Gone.DeadlinePassed(0L) else cut(taken)

/** The deadline passed with [taken] bytes queued: the direction is reset, so the peer reads no part as the whole. */
internal fun CoreSendStream.cut(taken: Int): StreamWrite.NotWritten {
    val why = Gone.DeadlinePassed(taken.toLong())
    if (!failed(why)) return stays()
    reset(codes.writeCut, AbortWhy.WriteCut)
    return why
}

internal fun CoreSendStream.over(
    why: Gone.Over,
    taken: Int,
): StreamWrite =
    when (why) {
        is Gone.Finished -> Gone.Finished
        is Gone.PeerStopped, is Gone.ConnectionEnded -> notWritten(why, taken)
    }

/**
 * What a write answers on a direction that is over. The first failure of a direction stays: a peer's stop is still the answer once the
 * connection has ended too, and a stop that comes after the connection's end changes nothing. So every write after the first failure
 * answers the same, whichever order the loop learned the ends in after it.
 */
internal fun CoreSendStream.notWritten(
    why: Gone.Over,
    taken: Int,
): StreamWrite.NotWritten {
    val failure =
        when (why) {
            is Gone.PeerStopped -> Gone.PeerStopped(why.code)
            is Gone.ConnectionEnded -> Gone.ConnectionEnded(why.end)
            is Gone.Finished -> return Gone.Finished
        }
    return if (failed(failure)) failure else stays()
}

/** The failure that ended the direction first. */
internal fun CoreSendStream.stays(): StreamWrite.NotWritten =
    when (val first = verdict()) {
        is Verdict.Failed -> first.why
        is Verdict.Writing, is Verdict.Reset -> raise(Raised.StreamClosed(id, QuicStreamSide.Write), QuicCloseCircumstance.Ended)
    }
