@file:OptIn(InternalBufferApi::class)

package com.ditchoom.sansio.testkit

import com.ditchoom.buffer.InternalBufferApi
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.pool.ByteSegments
import com.ditchoom.buffer.pool.byteSegmentsOfChunk
import com.ditchoom.buffer.pool.forEachRunInPlace

/**
 * The one run of [ByteSegments] a machine kept (an inlet keeps one run over its receive chunk), read in place until the
 * segments are closed. Fails on segments of several runs: a test that may meet those reads them with `forEachRun`.
 */
public fun ByteSegments.view(): ReadBuffer {
    var only: ReadBuffer = ReadBuffer.EMPTY_BUFFER
    var runs = 0
    forEachRunInPlace {
        only = it
        runs++
    }
    check(runs <= 1) { "kept segments of $runs runs: read them with forEachRun" }
    return only
}

/**
 * A test's constant body, handed to an outlet as owned [ByteSegments] round after round with no copy and no allocation.
 * Closing the segments frees [bytes] the way a plain buffer is freed, which for a managed (heap) buffer is nothing, so give
 * it a managed buffer: the test keeps it for its whole life. A test whose offer comes back full closes the segments it was
 * given back. (A wrapper that ignored the free would lose the buffer's own fast copy path, and a copy is what the
 * allocation gates catch.)
 */
public class ConstantBody(
    private val bytes: ReadBuffer,
) {
    private val from = bytes.position()

    /** Owned segments over the whole body, from its first byte. */
    public fun segments(): ByteSegments {
        bytes.position(from)
        return byteSegmentsOfChunk(bytes)
    }
}
