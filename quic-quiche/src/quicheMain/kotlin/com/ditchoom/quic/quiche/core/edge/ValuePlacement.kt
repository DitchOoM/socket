package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.codec.Encoder
import com.ditchoom.outcome.DeadlinePassed
import com.ditchoom.quic.Gone
import com.ditchoom.quic.NeverThis
import com.ditchoom.quic.NotNow
import com.ditchoom.quic.SendEnd
import com.ditchoom.quic.StreamRoom
import com.ditchoom.quic.StreamSend
import com.ditchoom.quic.quiche.core.stream.WriteEnd
import com.ditchoom.transport.Deadline

/** The most bytes one value sent on a stream may take, 1 MiB. */
internal const val VALUE_MAX_BYTES = 16 * OUTBOX_CAPACITY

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
        val why: Gone.Over,
    ) : ValueWritten
}

internal fun SendEnd.writeEnd(): WriteEnd =
    when (this) {
        SendEnd.More -> WriteEnd.More
        SendEnd.Finish -> WriteEnd.Finish
    }

/** What a try-send of one value answers. */
internal inline fun Placed.answer(full: () -> NotNow.WindowFull): StreamSend =
    when (this) {
        is Queued -> answer(full)
        is Placed.TooLarge -> NeverThis.TooLarge(needed.bytes, VALUE_MAX_BYTES.bytes)
    }

/** As the sender: [SendOutbox.place], waiting for room as [policy] allows; each try encodes the value again. */
internal suspend fun <T> SendOutbox.placeWaiting(
    value: T,
    encoder: Encoder<T>,
    end: WriteEnd,
    policy: Deadline,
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
            is Gone.Over -> return ValueWritten.Over(room)
        }
    }
}
