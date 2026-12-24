@file:OptIn(com.ditchoom.buffer.InternalBufferApi::class)

package com.ditchoom.http.client

import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.pool.ByteSegments
import com.ditchoom.buffer.pool.forEachRunInPlace

/**
 * The one run of a content piece, read in place: a piece is what the connection's inlet kept (one run over its receive
 * chunk), valid until the piece is closed. Allocates nothing.
 */
internal fun ByteSegments.onlyRun(): ReadBuffer {
    var only: ReadBuffer = ReadBuffer.EMPTY_BUFFER
    var runs = 0
    // In place: a decoder that keeps the buffer it was given reads whatever the chunk holds then.
    forEachRunInPlace {
        only = it
        runs++
    }
    if (runs > 1) throw PieceOfManyRuns(runs)
    return only
}

/** A content piece came in [runs] runs: the inlet keeps one run per piece, so the connection's assembly is wrong. */
internal class PieceOfManyRuns(
    val runs: Int,
) : IllegalStateException()
