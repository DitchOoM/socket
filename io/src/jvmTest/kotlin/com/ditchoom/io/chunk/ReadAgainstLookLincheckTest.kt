@file:OptIn(InternalIoApi::class, com.ditchoom.sansio.ExperimentalSansIoApi::class)

package com.ditchoom.io.chunk

import com.ditchoom.io.ChunkedReads
import com.ditchoom.io.Deadline
import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.LinkFailures
import com.ditchoom.io.MonotonicClock
import com.ditchoom.io.ReadInProgress
import com.ditchoom.outcome.TransferFailed
import org.jetbrains.lincheck.datastructures.ModelCheckingOptions
import org.jetbrains.lincheck.datastructures.Operation
import org.jetbrains.lincheck.datastructures.Validate
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.test.Test
import kotlin.time.Duration

/**
 * A reader against a half-close's look at the link against the link's close, model checked over the real [ChunkedReads] (its turn,
 * its held bytes). The reader is one coroutine, as on a real link ([read] is the one non-parallel group); the look and the close
 * come from others. [Validate]: a reader is never failed with [ReadInProgress] because a look had the turn.
 * (The order of the bytes a look finds is [LookForLossTests]'.)
 */
class ReadAgainstLookModel {
    private val failedByTheLook = AtomicBoolean()

    private class Reset : RuntimeException()

    // The link is reset from the start: every look and every read finds that, and a read that finds it gives its turn back.
    private val source =
        object : ChunkReads {
            override fun now(): Any = Reset()

            override suspend fun next(deadline: Duration): Any = NotNow
        }

    private val reads =
        object : ChunkedReads(source, clock = MonotonicClock) {
            override fun failureOf(thrown: Throwable): TransferFailed? = if (thrown is Reset) LinkFailures.peerReset else null
        }

    // What a read verb does (ByteIn.read): the wait is for the look's end when a look had the turn, and the read goes on from there.
    @Operation(nonParallelGroup = "reader")
    suspend fun read() {
        try {
            var taken = reads.takeNow(1)
            while (reads.isNotNow(taken)) {
                val answer =
                    try {
                        reads.takeWaiting(Deadline.UntilClosed, 1)
                    } catch (thrown: Throwable) {
                        reads.waitThrew(thrown)
                    }
                taken = reads.landed(answer, 1)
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
