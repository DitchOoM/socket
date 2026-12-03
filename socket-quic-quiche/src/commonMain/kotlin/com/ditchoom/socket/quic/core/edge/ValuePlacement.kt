package com.ditchoom.socket.quic.core.edge

import com.ditchoom.buffer.codec.EncodeContext
import com.ditchoom.buffer.codec.Encoder
import com.ditchoom.buffer.codec.WireSize
import com.ditchoom.buffer.flow.WritePolicy
import com.ditchoom.buffer.freeIfNeeded
import com.ditchoom.socket.quic.SendEnd
import com.ditchoom.socket.quic.StreamRoom
import com.ditchoom.socket.quic.StreamSend
import com.ditchoom.socket.quic.core.stream.WriteEnd
import com.ditchoom.socket.quic.core.udp.PastEndWriter

/** The most bytes one value sent on a stream may take: the queue's bound for memory handed over whole, 1 MiB. */
internal const val VALUE_MAX_BYTES = OUTBOX_LENT_CAPACITY

/** What placing one encoded value in a stream's queue came to: what the queue answered, or [TooLarge]. */
internal sealed interface Placed {
    /** The value's encoding needs [needed] bytes, more than [VALUE_MAX_BYTES]: nothing was queued. */
    class TooLarge(
        val needed: Int,
    ) : Placed
}

/** What a suspending send of one value came to, as its sender. */
internal sealed interface ValueWritten {
    /** All of the value is queued, and our FIN after it when it was asked for. */
    data object Taken : ValueWritten

    class TooLarge(
        val needed: Int,
    ) : ValueWritten

    /** No room came before the deadline: nothing of the value was queued. */
    data object DeadlinePassed : ValueWritten

    class Over(
        val why: StreamSend.NotSent.Over,
    ) : ValueWritten
}

internal fun SendEnd.writeEnd(): WriteEnd =
    when (this) {
        SendEnd.More -> WriteEnd.More
        SendEnd.Finish -> WriteEnd.Finish
    }

/**
 * [SendOutbox.place] as a [SendOutbox.lend] and a [SendOutbox.handOver]: encodes [value] into lent memory, through a
 * [PastEndWriter], and hands it over whole. A value larger than the memory first lent is encoded once more into memory
 * of the size it needs. What [encoder] throws frees the memory and is rethrown unchanged.
 */
internal fun <T> SendOutbox.placeLent(
    value: T,
    encoder: Encoder<T>,
    end: WriteEnd,
): Placed {
    val context = EncodeContext.Empty
    var size =
        when (val wire = encoder.wireSize(value, context)) {
            is WireSize.Exact -> if (wire.bytes > VALUE_MAX_BYTES) return Placed.TooLarge(wire.bytes) else wire.bytes
            is WireSize.BackPatch -> encoder.sizeHint(value, context).coerceIn(1, VALUE_MAX_BYTES)
        }
    while (true) {
        val lent = lend(maxOf(size, 1))
        val bytes = lent.bytes
        bytes.resetForWrite()
        val room = minOf(bytes.capacity, VALUE_MAX_BYTES)
        val writer = PastEndWriter(bytes, room)
        freedIfThrown({ bytes.freeIfNeeded() }) { encoder.encode(writer, value, context) }
        val needed = writer.needed()
        if (needed <= room) {
            writer.flip()
            val queued = handOver(lent, end)
            when (queued) {
                is Queued.All -> Unit
                is Queued.Part, is Queued.Ended -> bytes.freeIfNeeded()
            }
            return queued
        }
        bytes.freeIfNeeded()
        if (needed > VALUE_MAX_BYTES) return Placed.TooLarge(needed)
        size = needed
    }
}

/** What a try-send of one value answers. */
internal fun Placed.answer(full: StreamSend.NotSent.WindowFull): StreamSend =
    when (this) {
        is Queued -> answer(full)
        is Placed.TooLarge -> StreamSend.NotSent.TooLarge(needed, VALUE_MAX_BYTES)
    }

/** As the sender: [SendOutbox.place], waiting for room as [policy] allows; each try encodes the value again. */
internal suspend fun <T> SendOutbox.placeWaiting(
    value: T,
    encoder: Encoder<T>,
    end: WriteEnd,
    policy: WritePolicy,
): ValueWritten {
    while (true) {
        when (val placed = place(value, encoder, end)) {
            is Placed.TooLarge -> return ValueWritten.TooLarge(placed.needed)
            is Queued.All -> return ValueWritten.Taken
            is Queued.Ended -> return ValueWritten.Over(placed.why())
            is Queued.Part -> Unit
        }
        when (val room = awaitRoom(policy)) {
            is StreamRoom.Room -> Unit
            is StreamRoom.DeadlinePassed -> return ValueWritten.DeadlinePassed
            is StreamRoom.Over -> return ValueWritten.Over(room.why)
        }
    }
}
