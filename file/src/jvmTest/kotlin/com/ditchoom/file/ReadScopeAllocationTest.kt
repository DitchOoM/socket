@file:OptIn(InternalIoApi::class, ExperimentalIoApi::class)

package com.ditchoom.file

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.ByteCount
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.WriteBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.freeIfNeeded
import com.ditchoom.buffer.pool.BufferPool
import com.ditchoom.file.path.FilePath
import com.ditchoom.io.ExperimentalIoApi
import com.ditchoom.io.InternalIoApi
import com.ditchoom.outcome.Failure
import com.ditchoom.outcome.Outcome
import com.ditchoom.testshared.AllocationWindows
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertTrue

/**
 * `ReadScope.read(at, length) { }` lends from a chunk of its factory, the shared pool here: once that is warm, one 48 B continuation a call
 * on the calling thread, and no chunk. The
 * scope here is a bare engine that fills the buffer without suspending, so the number is the verb's own. `jvmAllocationC1Test`
 * runs it again with C2 off, where nothing is scalar-replaced.
 */
class ReadScopeAllocationTest {
    private class Filled : ReadScope {
        override val bufferFactory: BufferFactory get() = BufferPool.io
        override val path: FilePath = FilePath.of("/x").fold({ it }, { error("$it") })

        // One answer, made once: boxing a ReadAt into an Outcome is the engine's cost to avoid, not this verb's.
        private val answer: Outcome<ReadAt, Failure> = Outcome.ok(ReadAt.got(MESSAGE))

        override suspend fun size(): Outcome<ByteCount, Failure> = Outcome.ok(MESSAGE.bytes)

        override suspend fun read(
            at: FilePosition,
            into: WriteBuffer,
        ): Outcome<ReadAt, Failure> {
            repeat(MESSAGE) { into.writeByte(3) }
            return answer
        }

        override suspend fun close(): Outcome<Unit, Failure> = Outcome.Ok
    }

    @Test
    fun aPositionedReadAllocatesNoChunkOnceThePoolIsWarm() =
        runBlocking {
            val scope = Filled()
            var sum = 0L
            repeat(WARM_UP) { scope.read(FilePosition.Start, MESSAGE.bytes) { sum += remaining + readByte() } }
            val id = Thread.currentThread().id
            val rounds =
                AllocationWindows
                    .roundsOn(longArrayOf(id), ROUNDS) {
                        repeat(OPS) {
                            scope.read(FilePosition.Start, MESSAGE.bytes) {
                                sum +=
                                    remaining + readByte()
                            }
                        }
                    }.all(0)
            // The shape this replaced, for the report: a chunk allocated and freed on every call.
            val allocating =
                AllocationWindows
                    .roundsOn(longArrayOf(id), ROUNDS) {
                        repeat(OPS) {
                            val chunk = BufferFactory.Default.allocate(MESSAGE.bytes)
                            scope.read(FilePosition.Start, chunk)
                            chunk.resetForRead()
                            sum += chunk.remaining()
                            chunk.freeIfNeeded()
                        }
                    }.all(0)
            println(
                "file ReadScope.read: ${rounds.min() / OPS} B/op; the per-call chunk it replaced: ${allocating.min() / OPS} B/op (sum $sum)",
            )
            // 48 B a read is the continuation of the one suspend helper the lent read calls (see readOrFailure). 0 B was only
            // reachable by folding the suspend call's value-class answer in the inline body, the shape Kotlin 2.4.21 and 2.5.0
            // mis-compile across modules (rule X of CoreDefaultsCheck), so 48 B is accepted. The chunk itself
            // (64 B here, 64 KiB in use) is never allocated per call, nor the pool's handle for it (32 B), which is what this pins.
            // C2 may also drop the continuation once it has inlined the helper: at most 48 B, never a chunk (64 B).
            assertTrue(rounds.min() <= OPS * HELPER_CONTINUATION_BYTES, "bytes per round of $OPS positioned reads: $rounds")
        }

    private companion object {
        const val HELPER_CONTINUATION_BYTES = 48L
        const val MESSAGE = 64
        const val OPS = 1_000
        const val WARM_UP = 5_000
        const val ROUNDS = 8
    }
}
