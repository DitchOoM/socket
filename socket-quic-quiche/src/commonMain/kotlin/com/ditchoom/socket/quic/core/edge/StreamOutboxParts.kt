@file:OptIn(ExperimentalAtomicApi::class)

package com.ditchoom.socket.quic.core.edge

import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.freeIfNeeded
import com.ditchoom.buffer.nativeMemoryAccess
import com.ditchoom.socket.quic.QuicCloseCircumstance
import com.ditchoom.socket.quic.QuicStreamId
import com.ditchoom.socket.quic.StreamRoom
import com.ditchoom.socket.quic.StreamSend
import com.ditchoom.socket.quic.core.life.ConnEnd
import com.ditchoom.socket.quic.core.stream.SendRefusal
import com.ditchoom.socket.quic.core.stream.WriteEnd
import com.ditchoom.socket.quic.core.udp.NativeBytes
import com.ditchoom.socket.quic.core.udp.ReadAddress
import kotlinx.coroutines.CancellableContinuation
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.coroutines.resume
import kotlin.time.Duration

/** Where a stream's send direction stands for its outbox. */
internal sealed interface OutboxState {
    data object Open : OutboxState

    /** Our FIN is queued behind the bytes before it: it goes with the step whose bytes end at the queue's count [at]. */
    class FinishAsked(
        val at: Long,
    ) : OutboxState

    /** quiche took our FIN. */
    data object FinTaken : OutboxState

    /** This side reset the direction. */
    data object ResetHere : OutboxState

    /** The peer stopped the direction, or the connection ended it. */
    class Over(
        val why: StreamSend.NotSent.Over,
    ) : OutboxState
}

/** What a sender waits for: room in the queue, or our FIN taken by quiche. */
internal enum class OutboxWants { Room, FinTaken }

/** The one sender's wait, if it waits. */
internal sealed interface OutboxParked {
    data object Nobody : OutboxParked

    class Waiting(
        val caller: CancellableContinuation<StreamRoom>,
        val wants: OutboxWants,
    ) : OutboxParked
}

/** Whether a wait is answered now, and with what. */
internal sealed interface OutboxReadiness {
    data object NotYet : OutboxReadiness

    class Now(
        val room: StreamRoom,
    ) : OutboxReadiness
}

internal val OUTBOX_ROOM_NOW = OutboxReadiness.Now(StreamRoom.Room)

/**
 * Copies [length] bytes of [from] into [chunk] at its position, moving both past them; the sender owns [chunk]'s position.
 * [from]'s limit is never written, and its position only once, past the bytes taken. [chunk] was checked native when made.
 */
internal fun copyInto(
    from: ReadBuffer,
    chunk: PlatformBuffer,
    length: Int,
) {
    val into = chunk.position()
    NativeBytes.addressing(
        chunk,
        at = { address -> NativeBytes.copyBuffer(from, length, address + into) },
        notAddressable = { raise(Raised.FactoryNotNative(chunk), QuicCloseCircumstance.Ended) },
    )
    chunk.position(into + length)
    from.position(from.position() + length)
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
        is OutboxState.Open, is OutboxState.FinTaken, is OutboxState.ResetHere, is OutboxState.Over -> WriteEnd.More
    }

/** What a wait for [wants] answers in [state], with [roomy] whether the queue is down to its low-water mark. */
internal fun readiness(
    state: OutboxState,
    wants: OutboxWants,
    roomy: Boolean,
): OutboxReadiness =
    when (state) {
        is OutboxState.Over -> OutboxReadiness.Now(StreamRoom.Over(state.why))
        is OutboxState.ResetHere -> OutboxReadiness.Now(StreamRoom.Over(StreamSend.NotSent.Finished))
        is OutboxState.FinTaken -> OUTBOX_ROOM_NOW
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
        is StreamOutbox -> listen(room)
        is NoRoomSource -> Unit
    }

internal const val OUTBOX_IDLE = 0
internal const val OUTBOX_SCHEDULED = 1

/** The bytes one stream queues at most: past them a send is told [StreamSend.NotSent.WindowFull]. */
internal const val OUTBOX_CAPACITY = 65_536

/**
 * The bytes buffers handed over whole may fill a stream's queue to, 1 MiB: more than copies may, since a lent buffer is
 * memory its sender already holds and the queue adds none. Past it a hand-over is told [StreamSend.NotSent.WindowFull].
 * A sender woken at [OUTBOX_LOW_WATER] hands over this much before it waits again, so a 64 KiB sender waits once in
 * sixteen sends. A constant, not the peer's stream window: the sender's memory stays bounded whatever a peer advertises.
 */
internal const val OUTBOX_LENT_CAPACITY = 16 * OUTBOX_CAPACITY

/** The smallest chunk the queue takes from the pool for copied bytes: later small sends join it. */
internal const val OUTBOX_COPY_CHUNK = 16_384

/** The free chunk slots a waiting sender is woken for. */
internal const val SEND_SLOTS_LOW_WATER = SEND_SLOTS / 4

/** The room a waiting sender is woken for. */
internal const val OUTBOX_LOW_WATER = OUTBOX_CAPACITY / 4

internal suspend fun StreamOutbox.awaitFor(
    wants: OutboxWants,
    deadline: Duration,
): StreamRoom {
    when (val now = ready(wants)) {
        is OutboxReadiness.Now -> return now.room
        is OutboxReadiness.NotYet -> Unit
    }
    if (deadline == Duration.INFINITE) return parkFor(wants)
    return withTimeoutOrNull(deadline) { parkFor(wants) } ?: StreamRoom.DeadlinePassed
}

/**
 * A cancelled wait installs no cancellation handler (one makes every resume allocate on the waking thread, the
 * loop's): it withdraws its park on its way out, and a wake that meets it cancelled is dropped.
 */
private suspend fun StreamOutbox.parkFor(wants: OutboxWants): StreamRoom {
    var mine: OutboxParked = OutboxParked.Nobody
    try {
        return suspendCancellableCoroutine { caller ->
            val waiting = OutboxParked.Waiting(caller, wants)
            mine = waiting
            park(waiting)
            // The loop may have made room between the first look and the park: look again, and take the wake back if so.
            when (val now = ready(wants)) {
                is OutboxReadiness.Now -> if (unpark(waiting)) caller.resume(now.room)
                is OutboxReadiness.NotYet -> Unit
            }
        }
    } finally {
        unpark(mine)
    }
}

/** Any thread: answers the sender's wait if what it waits for is there. */
internal fun StreamOutbox.wake() {
    val now = parkedNow()
    if (now !is OutboxParked.Waiting) return
    when (val answer = ready(now.wants)) {
        is OutboxReadiness.Now -> if (unpark(now)) now.caller.resume(answer.room)
        is OutboxReadiness.NotYet -> Unit
    }
}

/** The address of [buffer]'s memory; memory without one cannot be queued. Read in place: no answer object is made. */
internal fun checkedAddress(
    stream: QuicStreamId,
    buffer: ReadBuffer,
): Long = (buffer.nativeMemoryAccess ?: raise(Raised.NotNative(stream, buffer), QuicCloseCircumstance.Ended)).nativeAddress.toLong()

/** A chunk the queue took from the pool has an address; memory without one goes back and raises. */
internal fun nativeOrFreed(chunk: PlatformBuffer) =
    when (NativeBytes.addressOf(chunk)) {
        is ReadAddress.At -> Unit
        is ReadAddress.NotAddressable -> {
            chunk.freeIfNeeded()
            raise(Raised.FactoryNotNative(chunk), QuicCloseCircumstance.Ended)
        }
    }
