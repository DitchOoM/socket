package com.ditchoom.socket.quic.core.edge

import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.ReadBuffer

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
    val joining = if (length > OUTBOX_CAPACITY) 0 else minOf(openRoom(), length)
    val rest = length - joining
    if (rest > 0 && slotsFree() == 0) return Queued.Part
    finishAt(tailCount() + length)
    val from = bytes.position()
    if (joining > 0) {
        copyInto(bytes, from, openChunk(), joining)
        extend(joining)
    }
    if (rest > OUTBOX_CAPACITY) {
        val own = fresh(rest)
        copyInto(bytes, from, own, rest)
        own.setLimit(rest)
        own.position(0)
        publish(own, rest, ChunkKind.Own)
    } else if (rest > 0) {
        val chunk = fresh(rest)
        copyInto(bytes, from + joining, chunk, rest)
        publish(chunk, rest, ChunkKind.Copies)
    }
    return Queued.All
}
