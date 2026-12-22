@file:OptIn(InternalIoApi::class)

package com.ditchoom.io.chunk

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.managed
import com.ditchoom.io.ChunkedReads
import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.ReadInProgress
import org.jetbrains.lincheck.datastructures.ModelCheckingOptions
import org.jetbrains.lincheck.datastructures.Operation
import org.jetbrains.lincheck.datastructures.Validate
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.time.Duration

/**
 * A reader against a half-close's look at the link against the link's close, model checked over the real [ChunkedReads] (its turn,
 * its held bytes). The reader is one coroutine, as on a real link ([read] is the one non-parallel group); the look and the close
 * come from others. [Validate]: a reader is never failed with [ReadInProgress] because a look had the turn.
 * (The order of the bytes a look finds is [LookForLossTests]'.)
 */
class ReadAgainstLookModel {
    private val calls = AtomicInteger()
    private val failedByTheLook = AtomicBoolean()

    private val source =
        object : ChunkReads {
            override fun now(): Any {
                val n = calls.incrementAndGet()
                if (n > 3) return NotNow
                return BufferFactory.managed().allocate(4).also { buffer ->
                    repeat(4) { buffer.writeByte((n * 10 + it).toByte()) }
                    buffer.resetForRead()
                }
            }

            override suspend fun next(deadline: Duration): Any = NotNow
        }

    private val reads = ChunkedReads(source)

    @Operation(nonParallelGroup = "reader")
    fun read() {
        try {
            val got = reads.takeNow(1)
            if (got === reads) {
                reads.readDone()
            }
        } catch (_: ReadInProgress) {
            failedByTheLook.set(true)
        }
    }

    @Operation
    fun look() {
        reads.lookForLoss()
    }

    @Operation
    fun close() {
        reads.close()
    }

    @Validate
    fun noReaderSawTheLook() {
        check(!failedByTheLook.get()) { "a read was failed with ReadInProgress while a look had the turn" }
    }
}

class ReadAgainstLookLincheckTest {
    @Test
    fun aReaderIsNeverFailedByALookWhateverOrderTheReadTheLookAndTheCloseMeet() {
        ModelCheckingOptions()
            .threads(3)
            .actorsPerThread(2)
            .actorsBefore(0)
            .actorsAfter(0)
            .iterations(60)
            .invocationsPerIteration(2000)
            .check(ReadAgainstLookModel::class.java)
    }
}
