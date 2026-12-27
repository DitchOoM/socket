@file:OptIn(com.ditchoom.io.InternalIoApi::class, EngineApi::class, com.ditchoom.sansio.ExperimentalSansIoApi::class)

package com.ditchoom.http.h3

import android.util.Log
import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.io.ByteIn
import com.ditchoom.io.ChunkedReads
import com.ditchoom.io.Deadline
import com.ditchoom.io.MonotonicClock
import com.ditchoom.io.ScopedReads
import com.ditchoom.io.chunk.ChunkReads
import com.ditchoom.io.chunk.NotNow
import com.ditchoom.io.read
import com.ditchoom.outcome.Failure
import com.ditchoom.quic.quiche.allocation.Rig
import com.ditchoom.quic.quiche.allocation.countOnArt
import com.ditchoom.sansio.EngineApi
import com.ditchoom.testkit.flight.recordedBlocking
import kotlin.test.Test
import kotlin.test.assertTrue
import kotlin.time.Duration

/**
 * A bounded read that has to wait costs the caller no allocation on ART either: the wait is one tail call into the source,
 * so the read has no continuation of its own. `ScopeShapeAllocationTest.aBoundedReadThatWaitsAllocatesNothingOnTheProcessClock`
 * holds it on C1; this is the same read counted by ART's allocation counter, where nothing is scalar-replaced.
 *
 * One round is one [Rig] operation of [READS] reads, so the one continuation of that operation is shared by all of them:
 * what remains per read is what a read itself allocates. Before the wait was a tail call that was 88 B on the JVM.
 */
class ChunkedReadsArtAllocationTest {
    /** A source with nothing at its first look, then the same bytes at its wait: every read takes the waiting loop. */
    private class LateBytes(
        private val bytes: ReadBuffer,
    ) : ChunkReads {
        override fun now(): Any = NotNow

        override suspend fun next(deadline: Duration): Any {
            bytes.position(0)
            return bytes
        }

        override fun giveBack(bytes: ReadBuffer) = Unit
    }

    @Test
    fun aBoundedReadThatWaitsAllocatesNothingOnArt() =
        recordedBlocking {
            val buffer = BufferFactory.Default.allocate(MESSAGE.bytes)
            repeat(MESSAGE) { buffer.writeByte(1) }
            buffer.resetForRead()
            val reads = ChunkedReads(LateBytes(buffer), clock = MonotonicClock)
            val link =
                object : ByteIn {
                    override val readPolicy: Deadline = Deadline.Within(Duration.parse("30s"))
                    override val scopedReads: ScopedReads = reads
                }
            var sum = 0L
            val rig =
                object : Rig(1) {
                    override suspend fun op() {
                        repeat(READS) {
                            link
                                .read {
                                    sum += remaining
                                    skip()
                                }.fold({ }, { failure: Failure -> error("$failure") })
                        }
                    }
                }
            val counted = countOnArt(rig)
            val perRead = counted.caller.min / READS
            val line =
                "[chunked reads ART] bounded waiting read: caller ${counted.caller.min} B per $READS reads = $perRead B/read (sum $sum)"
            Log.i("ChunkedReadsArt", line)
            println(line)
            assertTrue(perRead < 1.0, line)
        }

    private companion object {
        const val MESSAGE = 64
        const val READS = 1000
    }
}
