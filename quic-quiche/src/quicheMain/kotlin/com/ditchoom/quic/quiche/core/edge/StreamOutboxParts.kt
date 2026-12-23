@file:OptIn(ExperimentalAtomicApi::class)

package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.freeIfNeeded
import com.ditchoom.buffer.nativeMemoryAccess
import com.ditchoom.quic.Gone
import com.ditchoom.quic.NotNow
import com.ditchoom.quic.QuicCloseCircumstance
import com.ditchoom.quic.QuicStreamId
import com.ditchoom.quic.StreamRoom
import com.ditchoom.quic.quiche.core.life.ConnEnd
import com.ditchoom.quic.quiche.core.stream.SendRefusal
import com.ditchoom.quic.quiche.core.stream.WriteEnd
import com.ditchoom.quic.quiche.core.udp.NativeBytes
import kotlin.concurrent.atomics.ExperimentalAtomicApi

/** Where a stream's send direction stands for its outbox. */
internal sealed interface OutboxState {
    /** The direction's bytes still go to quiche. */
    sealed interface Going : OutboxState

    /** The sender may queue. */
    data object Open : Going

    /** Our FIN is queued behind the bytes before it: it goes with the step whose bytes end at the queue's count [at]. */
    class FinishAsked(
        val at: Long,
    ) : Going

    /** The connection passed the close point of a graceful close: every later send is refused for [why], and the queue goes on as [was]. */
    class Closing(
        val why: Gone.Over,
        val was: Going,
    ) : OutboxState,
        Queued.Ended

    /** quiche took our FIN. */
    data object FinTaken : OutboxState

    /** This side reset the direction. */
    data object ResetHere : OutboxState

    /** The peer stopped the direction, or the connection ended it. */
    class Over(
        val why: Gone.Over,
    ) : OutboxState,
        Queued.Ended
}

/** What a sender waits for: room in the queue, or our FIN taken by quiche. */
internal enum class OutboxWants { Room, FinTaken }

/** Whether a wait is answered now, and with what. */
internal sealed interface OutboxReadiness {
    data object NotYet : OutboxReadiness

    class Now(
        val room: StreamRoom,
    ) : OutboxReadiness
}

internal val OUTBOX_ROOM_NOW = OutboxReadiness.Now(StreamRoom.Room)

/**
 * Copies [length] bytes of [from], from its index [at] on, into [chunk] at its position, moving only [chunk] past them:
 * [from]'s position and limit are never written. The sender owns [chunk]'s position (the stream's one sender, by its
 * gate), so [chunk] is its own writer-only view for a caller's heap bytes. [chunk] was checked native when made.
 */
internal fun copyInto(
    from: ReadBuffer,
    at: Int,
    chunk: PlatformBuffer,
    length: Int,
) {
    val into = chunk.position()
    if (chunk.nativeMemoryAccess == null) raise(Raised.FactoryNotNative(chunk), QuicCloseCircumstance.Ended)
    chunk.set(into, from, at, length)
    chunk.position(into + length)
}

/**
 * How the loop's step that hands quiche [length] bytes from the queue's count [sent] ends in [state]: with our FIN
 * only when those bytes end where it was asked for. The loop may read the tail before the sender's last bytes are
 * published and the state after, so the tail it read does not say where the FIN goes.
 */
internal fun stepEnd(
    state: OutboxState,
    sent: Long,
    length: Int,
): WriteEnd =
    when (state) {
        is OutboxState.FinishAsked -> if (sent + length == state.at) WriteEnd.Finish else WriteEnd.More
        is OutboxState.Closing -> stepEnd(state.was, sent, length)
        is OutboxState.Open, is OutboxState.FinTaken, is OutboxState.ResetHere, is OutboxState.Over -> WriteEnd.More
    }

/** What a wait for [wants] answers in [state], with [roomy] whether the queue is down to its low-water mark. */
internal fun readiness(
    state: OutboxState,
    wants: OutboxWants,
    roomy: Boolean,
): OutboxReadiness =
    when (state) {
        is OutboxState.Over -> OutboxReadiness.Now(state.why)
        is OutboxState.ResetHere -> OutboxReadiness.Now(Gone.Finished)
        is OutboxState.FinTaken -> OUTBOX_ROOM_NOW
        is OutboxState.Closing ->
            when (wants) {
                OutboxWants.Room -> OutboxReadiness.Now(state.why)
                // Our FIN was asked for before the point and goes, so the wait goes on.
                OutboxWants.FinTaken -> OutboxReadiness.NotYet
            }
        is OutboxState.Open, is OutboxState.FinishAsked ->
            when (wants) {
                OutboxWants.Room -> if (roomy) OUTBOX_ROOM_NOW else OutboxReadiness.NotYet
                OutboxWants.FinTaken -> OutboxReadiness.NotYet
            }
    }

/** The end a refused send reports. */
internal fun SendRefusal.end(): ConnEnd =
    when (this) {
        is SendRefusal.PastClose -> end
        is SendRefusal.Ended -> end
    }

/** Told on the loop when a stream's send queue handed quiche bytes: the stream's receiver, holding a reply it could not send. */
internal sealed interface RoomListener

/** A send queue no receiver listens to. */
internal object NoRoomListener : RoomListener

internal fun RoomListener.roomMade() =
    when (this) {
        is StreamInbox -> roomMade()
        is NoRoomListener -> Unit
    }

/** What a receive direction listens to for send room: its stream's send queue, or nothing on a receive-only stream. */
internal sealed interface RoomSource

/** A receive-only stream: no send queue makes room. */
internal object NoRoomSource : RoomSource

internal fun RoomSource.listen(room: RoomListener) =
    when (this) {
        is SendOutbox -> listen(room)
        is NoRoomSource -> Unit
    }

/** Whether a reply queued now would be taken, or will never be: either way nothing is to be waited for. */
internal enum class RoomNow { Yes, No }

internal fun RoomSource.hasRoom(): RoomNow =
    when (this) {
        is SendOutbox ->
            when (ready(OutboxWants.Room)) {
                is OutboxReadiness.Now -> RoomNow.Yes
                is OutboxReadiness.NotYet -> RoomNow.No
            }
        is NoRoomSource -> RoomNow.Yes
    }

/** The bytes one stream queues at most: past them a send is told [NotNow.WindowFull]. */
internal const val OUTBOX_CAPACITY = 65_536

/** The largest chunk the queue takes from the pool for copied bytes or a value by default: later small sends join it. */
internal const val OUTBOX_COPY_CHUNK = 16_384

/** The smallest run of a caller's segments the queue keeps as it is: a smaller one is cheaper to copy than the hold on it is to make. */
internal const val ADOPT_FROM_BYTES = OUTBOX_COPY_CHUNK

/**
 * The smallest: a stream's first chunk, so a stream that sends a request and finishes holds (and leaves in the pool) 2 KiB,
 * not 16; each chunk after it is twice the one before, up to [OUTBOX_COPY_CHUNK].
 */
internal const val OUTBOX_FIRST_COPY_CHUNK = 2_048

/** The chunks one stream queues at most. */
internal const val SEND_SLOTS = 64

/** The free chunk slots a waiting sender is woken for. */
internal const val SEND_SLOTS_LOW_WATER = SEND_SLOTS / 4

/** The room a waiting sender is woken for. */
internal const val OUTBOX_LOW_WATER = OUTBOX_CAPACITY / 4

/** The address of [buffer]'s memory; memory without one cannot be queued. Read in place: no answer object is made. */
internal fun checkedAddress(
    stream: QuicStreamId,
    buffer: ReadBuffer,
): Long = (buffer.nativeMemoryAccess ?: raise(Raised.NotNative(stream, buffer), QuicCloseCircumstance.Ended)).nativeAddress.toLong()

/** A chunk the queue took from the pool has an address; memory without one goes back and raises. */
internal fun nativeOrFreed(chunk: PlatformBuffer) =
    NativeBytes.addressing(
        chunk,
        { },
        {
            chunk.freeIfNeeded()
            raise(Raised.FactoryNotNative(chunk), QuicCloseCircumstance.Ended)
        },
    )

/** The copy chunk after [queued] chunks: [first] for the first, twice the one before it for each after, up to [OUTBOX_COPY_CHUNK]. */
internal fun copyChunkAfter(
    first: Int,
    queued: Long,
): Int = minOf(first shl minOf(queued, 8L).toInt(), OUTBOX_COPY_CHUNK)
