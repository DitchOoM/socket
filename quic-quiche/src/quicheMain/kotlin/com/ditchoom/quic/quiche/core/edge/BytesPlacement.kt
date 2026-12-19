package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.freeIfNeeded

/**
 * Inside the sender's gate: copies all [length] bytes of [bytes] from their position, or none, never moving them, taken
 * whole while the queue is under [OUTBOX_CAPACITY] as a value is. They fill the open chunk and go on in one [fresh]
 * chunk, or, past [OUTBOX_CAPACITY], in a chunk of their own. [finishAt] is told the count the bytes end at before any
 * of them is published, so our FIN, when asked for, goes with them.
 */
internal inline fun SendChunks.copyWhole(
    bytes: ReadBuffer,
    length: Int,
    fresh: (Int) -> PlatformBuffer,
    finishAt: (Long) -> Unit,
): Queued {
    if (queued() >= OUTBOX_CAPACITY) return Queued.Part
    if (length - (if (length > OUTBOX_CAPACITY) 0 else minOf(openRoom(), length)) > 0 && slotsFree() == 0) return Queued.Part
    return copyPast(bytes, bytes.position(), length, fresh, finishAt)
}

/**
 * Inside the sender's gate: copies all [length] bytes of [bytes] from the index [from] past the queue's bounds, and never
 * fails for want of room: the chunk list grows as it must. For the rest of a message already started, which must finish; the
 * bytes it adds are bounded by that message's own size. Otherwise as [copyWhole].
 */
internal inline fun SendChunks.copyPast(
    bytes: ReadBuffer,
    from: Int,
    length: Int,
    fresh: (Int) -> PlatformBuffer,
    finishAt: (Long) -> Unit,
): Queued {
    val joining = if (length > OUTBOX_CAPACITY) 0 else minOf(openRoom(), length)
    val rest = length - joining
    finishAt(tailCount() + length)
    if (joining > 0) {
        joinOpen(bytes, from, joining)
    }
    // A chunk is the sender's until the queue has it: a copy or a publish that throws gives it back here.
    if (rest > OUTBOX_CAPACITY) {
        val own = fresh(rest)
        var queued = false
        try {
            copyInto(bytes, from, own, rest)
            own.setLimit(rest)
            own.position(0)
            publishOwn(own, rest)
            queued = true
        } finally {
            if (!queued) own.freeIfNeeded()
        }
    } else if (rest > 0) {
        val chunk = fresh(rest)
        var queued = false
        try {
            copyInto(bytes, from + joining, chunk, rest)
            publishCopy(chunk, rest)
            queued = true
        } finally {
            if (!queued) chunk.freeIfNeeded()
        }
    }
    return Queued.All
}
