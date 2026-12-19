package com.ditchoom.http.h3

import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.freeIfNeeded
import com.ditchoom.buffer.pool.BufferPool

/** The most a declared `content-length` reserves before any of the body has arrived: a peer's claim is not a reason to allocate. */
private const val MOST_RESERVED = 1 shl 20

/**
 * Collects a body into one buffer the caller owns, each piece copied once, into its place: [pull] answers the next borrowed
 * piece, or null at the end. A body of the declared length [expected] (up to what a claim may reserve) never moves again; one
 * that outgrows its buffer moves to one twice the size, as any growing buffer does. A body that fails is not returned short:
 * the buffer goes back and the failure is thrown.
 */
internal suspend inline fun BufferPool.collectBody(
    expected: Long,
    pull: () -> ReadBuffer?,
): ReadBuffer {
    var out: PlatformBuffer = allocate(expected.coerceIn(1L, MOST_RESERVED.toLong()).toInt().bytes)
    try {
        while (true) {
            val chunk = pull() ?: break
            val n = chunk.remaining()
            if (n > out.remaining()) out = grown(out, n)
            out.write(chunk)
        }
    } catch (t: Throwable) {
        out.freeIfNeeded()
        throw t
    }
    out.resetForRead()
    return out
}

/** [full], emptied into a buffer with room for [need] more bytes, which is at least twice as big. */
@PublishedApi
internal fun BufferPool.grown(
    full: PlatformBuffer,
    need: Int,
): PlatformBuffer {
    val held = full.position()
    val bigger = allocate(maxOf(held * 2, held + need).bytes)
    full.resetForRead()
    bigger.write(full)
    full.freeIfNeeded()
    return bigger
}
