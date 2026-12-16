package com.ditchoom.quic.quiche.core.stream

import com.ditchoom.io.loop.Confined
import com.ditchoom.io.loop.pool.FixedPool
import com.ditchoom.quic.DiscardWhy
import com.ditchoom.quic.QuicStreamId
import com.ditchoom.quic.quiche.core.observe.discarded

/**
 * Reads what quiche holds for a stream nobody will read, into a borrowed [DrainSlot], and drops it. Reading is what
 * hands the peer its flow-control credit back and, at the peer's FIN or reset, lets quiche let the stream go. Inside
 * the connection only.
 */
@Confined
internal class StreamDrain(
    private val io: StreamIo,
    private val slots: FixedPool<DrainSlot>,
) {
    /**
     * Drops what quiche holds for [id] now: the peer's side's ending when the drain met it, else [Side.Open]. With no
     * slot free quiche keeps the data, and the stream stays readable for the next wake.
     */
    fun drop(
        id: QuicStreamId,
        why: DiscardWhy,
    ): Side =
        slots.take({ slot ->
            try {
                dropInto(id, slot, why)
            } finally {
                slots.give(slot)
            }
        }, { Side.Open })

    private fun dropInto(
        id: QuicStreamId,
        slot: DrainSlot,
        why: DiscardWhy,
    ): Side {
        var total = 0
        while (true) {
            io.recv(id, slot.address, slot.capacity).fold(
                more = { bytes -> if (bytes == 0) return dropped(id, total, false, why, Side.Open) else total += bytes },
                last = { bytes -> return dropped(id, total + bytes, true, why, Side.Finished) },
                nothingYet = { return dropped(id, total, false, why, Side.Open) },
                gone = { return dropped(id, total, false, why, Side.Open) },
                reset = { code -> return dropped(id, total, false, why, Side.Reset(code)) },
                error = { return dropped(id, total, false, why, Side.Refused) },
            )
        }
    }

    /** What the drain read and dropped is told once, when it stops reading: [total] bytes, and the peer's FIN when [fin]. */
    private fun dropped(
        id: QuicStreamId,
        total: Int,
        fin: Boolean,
        why: DiscardWhy,
        side: Side,
    ): Side {
        if (total > 0 || fin) io.facts.discarded(id.id, total, fin, why)
        return side
    }
}
