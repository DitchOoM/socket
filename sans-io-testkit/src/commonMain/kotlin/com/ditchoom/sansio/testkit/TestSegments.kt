@file:OptIn(InternalBufferApi::class)

package com.ditchoom.sansio.testkit

import com.ditchoom.buffer.InternalBufferApi
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.pool.ByteSegments
import com.ditchoom.buffer.pool.byteSegmentsOfChunk

/**
 * The one run of [ByteSegments] a machine kept (an inlet keeps one run over its receive chunk), read in place until the
 * segments are closed. Fails on segments of several runs: a test that may meet those reads them with `forEachRun`.
 */
public fun ByteSegments.view(): ReadBuffer {
    var only: ReadBuffer = ReadBuffer.EMPTY_BUFFER
    var runs = 0
    forEachRun {
        only = it
        runs++
    }
    check(runs <= 1) { "kept segments of $runs runs: read them with forEachRun" }
    return only
}

/**
 * A test's constant body, handed to an outlet as owned [ByteSegments] round after round with no copy and no allocation:
 * closing the segments frees nothing, the test keeps [bytes] for its whole life. A test whose offer comes back full closes
 * the segments it was given back.
 */
public class ConstantBody(
    bytes: ReadBuffer,
) {
    private val from = bytes.position()
    private val kept: PlatformBuffer =
        object : PlatformBuffer by bytes as PlatformBuffer {
            override fun freeNativeMemory() = Unit
        }

    /** Owned segments over the whole body, from its first byte. */
    public fun segments(): ByteSegments {
        kept.position(from)
        return byteSegmentsOfChunk(kept)
    }
}
