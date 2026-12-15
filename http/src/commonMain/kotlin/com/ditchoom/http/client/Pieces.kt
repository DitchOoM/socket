package com.ditchoom.http.client

import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.pool.ByteSegments

/**
 * The one run of a content piece, read in place: a piece is what the connection's inlet kept (one run over its receive
 * chunk), valid until the piece is closed. Allocates nothing.
 */
internal fun ByteSegments.onlyRun(): ReadBuffer {
    var only: ReadBuffer = ReadBuffer.EMPTY_BUFFER
    var runs = 0
    forEachRun {
        only = it
        runs++
    }
    check(runs <= 1) { "a content piece is one kept run; this one has $runs" }
    return only
}
