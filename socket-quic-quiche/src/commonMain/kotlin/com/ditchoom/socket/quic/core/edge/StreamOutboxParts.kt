@file:OptIn(ExperimentalAtomicApi::class)

package com.ditchoom.socket.quic.core.edge

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.freeIfNeeded
import com.ditchoom.socket.quic.QuicCloseCircumstance
import com.ditchoom.socket.quic.StreamRoom
import com.ditchoom.socket.quic.StreamSend
import com.ditchoom.socket.quic.StreamWrite
import com.ditchoom.socket.quic.core.life.ConnEnd
import com.ditchoom.socket.quic.core.stream.SendRefusal
import com.ditchoom.socket.quic.core.stream.WriteEnd
import com.ditchoom.socket.quic.core.udp.HeapInto
import com.ditchoom.socket.quic.core.udp.NativeBytes
import com.ditchoom.socket.quic.core.udp.ReadAddress
import com.ditchoom.socket.quic.core.udp.heapIntoOf
import kotlinx.coroutines.CancellableContinuation
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi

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
    ) : OutboxState,
        Queued.Ended
}

/** What a sender waits for: room in the queue, or our FIN taken by quiche. */
internal enum class OutboxWants { Room, FinTaken }

/**
 * A stream's one sender: no sending call, one under way, or that call waiting for what it [Waiting.wants]. A sending
 * call takes it [Free] to [Sending] and gives it back when it returns; only the call that holds it waits, so there is
 * never a wait without a sender, nor two.
 */
internal sealed interface OutboxSender {
    data object Free : OutboxSender

    data object Sending : OutboxSender

    class Waiting(
        val caller: CancellableContinuation<StreamRoom>,
        val wants: OutboxWants,
    ) : OutboxSender
}

/** Whether a sending call took the stream's sender, or another call holds it. */
internal enum class SenderClaim { Taken, Busy }

/** Takes the sender for one sending call, which gives it back with [release]; never waits. */
internal fun AtomicReference<OutboxSender>.claim(): SenderClaim =
    if (compareAndSet(OutboxSender.Free, OutboxSender.Sending)) SenderClaim.Taken else SenderClaim.Busy

/** The call that [claim]ed the sender returns: its wait, if any, was already withdrawn or answered. */
internal fun AtomicReference<OutboxSender>.release() = store(OutboxSender.Free)

/** [block] as one sending call holding the sender, given back on every way out; [busy] when another holds it. */
internal inline fun <R> AtomicReference<OutboxSender>.held(
    busy: R,
    block: () -> R,
): R {
    if (claim() == SenderClaim.Busy) return busy
    try {
        return block()
    } finally {
        release()
    }
}

internal val SENDER_BUSY: StreamSend = StreamSend.NotSent.SenderBusy
internal val WRITE_BUSY: StreamWrite = StreamWrite.NotWritten.SenderBusy

/** What queueing as the sender came to: [All] taken, a [Part] or none for want of room, or the direction [Ended]. */
internal sealed interface Queued {
    /** An answer that leaves nothing to wait for: all that asking for our FIN can come to. */
    sealed interface Settled : Queued

    data object All : Settled

    data object Part : Queued

    /** The direction is over, as [why] says. */
    sealed interface Ended : Settled

    /** This side finished or reset the direction. */
    data object FinishedHere : Ended
}

/** Why the direction is over. */
internal fun Queued.Ended.why(): StreamSend.NotSent.Over =
    when (this) {
        is Queued.FinishedHere -> StreamSend.NotSent.Finished
        is OutboxState.Over -> why
    }

/** What a send answers for [this], with [full] the stream's one answer for want of room. */
internal fun Queued.answer(full: StreamSend.NotSent.WindowFull): StreamSend =
    when (this) {
        is Queued.All -> StreamSend.Sent
        is Queued.Part -> full
        is Queued.Ended -> why()
    }

/** Whether a wait is answered now, and with what. */
internal sealed interface OutboxReadiness {
    data object NotYet : OutboxReadiness

    class Now(
        val room: StreamRoom,
    ) : OutboxReadiness
}

internal val OUTBOX_ROOM_NOW = OutboxReadiness.Now(StreamRoom.Room)

/** The queue's memory: made on the first send, so a stream that sends nothing holds none. */
internal sealed interface OutboxRing {
    data object None : OutboxRing

    /** [into] is how the one sender copies a caller's heap bytes into the ring. */
    class Held(
        val buffer: PlatformBuffer,
        val address: Long,
        val into: HeapInto,
    ) : OutboxRing
}

/** Copies [taking] bytes of [bytes] into the ring at the queue's [queued] count, wrapping at its end. */
internal fun OutboxRing.Held.copyIn(
    bytes: ReadBuffer,
    queued: Long,
    taking: Int,
) {
    val at = (queued % OUTBOX_CAPACITY).toInt()
    val first = minOf(taking, OUTBOX_CAPACITY - at)
    copyIntoRing(bytes, address, at, first, into)
    if (taking > first) copyIntoRing(bytes, address, 0, taking - first, into)
}

/**
 * Copies [length] bytes of [from] to the ring memory at [address] + [at], moving [from]'s position once, past them; [into]
 * is the ring's own, used by its one sender. [from]'s limit is never written, so one buffer may be read by other threads
 * while it is copied.
 */
internal fun copyIntoRing(
    from: ReadBuffer,
    address: Long,
    at: Int,
    length: Int,
    into: HeapInto,
) {
    NativeBytes.copyBuffer(from, length, address + at, into)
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

/** A queue's memory of [capacity] bytes from [factory], which the connect checked makes memory with an address. */
internal fun ringOf(
    factory: BufferFactory,
    capacity: Int,
): OutboxRing.Held {
    val buffer = factory.allocate(capacity)
    val address =
        when (val at = NativeBytes.addressOf(buffer)) {
            is ReadAddress.At -> at.address
            is ReadAddress.NotAddressable -> {
                buffer.freeNativeMemory()
                raise(Raised.FactoryNotNative(buffer), QuicCloseCircumstance.Ended)
            }
        }
    return OutboxRing.Held(buffer, address, heapIntoOf(buffer, address))
}

/** The sender's queue memory, made on its first use. */
internal fun AtomicReference<OutboxRing>.held(factory: BufferFactory): OutboxRing.Held =
    when (val now = load()) {
        is OutboxRing.Held -> now
        is OutboxRing.None -> ringOf(factory, OUTBOX_CAPACITY).also { store(it) }
    }

/** The queue's memory goes back to the connection's factory, once. */
internal fun AtomicReference<OutboxRing>.letGo() {
    when (val now = load()) {
        is OutboxRing.Held -> if (compareAndSet(now, OutboxRing.None)) now.buffer.freeIfNeeded()
        is OutboxRing.None -> Unit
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

/** The room a waiting sender is woken for. */
internal const val OUTBOX_LOW_WATER = OUTBOX_CAPACITY / 4
