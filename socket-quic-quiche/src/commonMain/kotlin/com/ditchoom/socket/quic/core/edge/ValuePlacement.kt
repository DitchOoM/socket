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

/** The most bytes one value sent on a stream may take: the queue's bound for memory handed over whole, 1 MiB. */
internal const val VALUE_MAX_BYTES = OUTBOX_LENT_CAPACITY

/** What placing one encoded value in a stream's queue came to. */
internal sealed interface Placed {
    /** The value was encoded whole and offered to the queue, which answered [queued]. */
    class Offered(
        val queued: Queued,
    ) : Placed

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
 * As the sender: encodes [value] into a buffer of the connection's pool, through a [PastEndWriter], and hands it over
 * whole, so all of the value is queued or none. A value larger than the buffer first taken is encoded once more into
 * one of the size it needs. What [encoder] throws frees the buffer and is rethrown unchanged.
 */
internal fun <T> StreamOutbox.placed(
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
            return Placed.Offered(queued)
        }
        bytes.freeIfNeeded()
        if (needed > VALUE_MAX_BYTES) return Placed.TooLarge(needed)
        size = needed
    }
}

/** What a try-send of one value answers. */
internal fun Placed.answer(full: StreamSend.NotSent.WindowFull): StreamSend =
    when (this) {
        is Placed.Offered -> queued.answer(full)
        is Placed.TooLarge -> StreamSend.NotSent.TooLarge(needed, VALUE_MAX_BYTES)
    }

/** As the sender: [placed], waiting for room as [policy] allows; each try encodes the value again. */
internal suspend fun <T> StreamOutbox.placedWaiting(
    value: T,
    encoder: Encoder<T>,
    end: WriteEnd,
    policy: WritePolicy,
): ValueWritten {
    while (true) {
        when (val placed = placed(value, encoder, end)) {
            is Placed.TooLarge -> return ValueWritten.TooLarge(placed.needed)
            is Placed.Offered ->
                when (val queued = placed.queued) {
                    is Queued.All -> return ValueWritten.Taken
                    is Queued.Ended -> return ValueWritten.Over(queued.why())
                    is Queued.Part -> Unit
                }
        }
        when (val room = awaitRoomHeld(policy)) {
            is StreamRoom.Room -> Unit
            is StreamRoom.DeadlinePassed -> return ValueWritten.DeadlinePassed
            is StreamRoom.Over -> return ValueWritten.Over(room.why)
        }
    }
}
