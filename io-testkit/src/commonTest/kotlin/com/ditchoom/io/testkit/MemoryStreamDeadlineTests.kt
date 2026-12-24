@file:OptIn(com.ditchoom.io.InternalIoApi::class, com.ditchoom.buffer.InternalBufferApi::class)

package com.ditchoom.io.testkit

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.managed
import com.ditchoom.buffer.pool.foreignByteSegments
import com.ditchoom.io.Deadline
import com.ditchoom.io.read
import com.ditchoom.io.write
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.time.Duration.Companion.nanoseconds

/** A write into memory never waits, so no deadline of it can pass, however slow the machine that runs the test is. */
class MemoryStreamDeadlineTests {
    private fun pieces() =
        List(PIECES) {
            BufferFactory.managed().allocate(1.bytes).apply {
                writeByte(1)
                resetForRead()
            }
        }

    private fun ReadBuffer.all(): Int = remaining().also { position(limit()) }

    @Test
    fun aMessageOfManyBuffersIsWholeUnderTheShortestDeadline() =
        runTest {
            val (left, right) = memoryStreamPair()
            left.write(foreignByteSegments(pieces()) { }, SHORTEST).fold({ }, { error("the write ended with $it") })
            left.closeWrite().fold({ }, { error("the finish ended with $it") })
            var came = 0
            while (right.read { came += unguarded().all() }.fold({ true }, { false })) Unit
            assertEquals(PIECES, came)
        }

    @Test
    fun aSinkInMemoryTakesAllOfItToo() =
        runTest {
            val out = MemoryByteOut()
            out.write(foreignByteSegments(pieces()) { }, SHORTEST).fold({ }, { error("the write ended with $it") })
            assertEquals(PIECES, out.received.remaining())
        }

    private companion object {
        const val PIECES = 2_048
        val SHORTEST = Deadline.Within(1.nanoseconds)
    }
}
