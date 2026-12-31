package com.ditchoom.file

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.ByteCount
import com.ditchoom.buffer.WriteBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.pool.BufferPool
import com.ditchoom.file.path.FilePath
import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.readEach
import com.ditchoom.outcome.Failure
import com.ditchoom.outcome.Outcome
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals

/** What a call made for a caller that was cancelled meanwhile is given back. */
@OptIn(InternalIoApi::class)
class CancelledCallerTests {
    @Test
    fun whatTheLaneMadeAndNobodyTookIsGivenBack() =
        runTest {
            val threads = HeldLane()
            val lane = FileLane(threads, capacity = 1)
            val given = ArrayList<String>()
            val caller =
                launch(start = CoroutineStart.UNDISPATCHED) {
                    lane.make({ given += it }) { Outcome.ok("made") }.fold({ error("answered") }, { error("$it") })
                }
            // The call runs to its end, and the cancellation comes before the caller is resumed.
            threads.runOne()
            caller.cancelAndJoin()
            assertEquals(listOf("made"), given)
            assertEquals(0, lane.busy)
        }

    @Test
    fun aCallThatFailedOrWasTakenIsNotGivenBack() =
        runTest {
            val threads = HeldLane()
            val lane = FileLane(threads, capacity = 1)
            val failing =
                launch(start = CoroutineStart.UNDISPATCHED) {
                    lane.make<String>({ error("gave back $it") }) { Outcome.failed(FileFailure.Busy) }.fold({ }, { })
                }
            threads.runOne()
            failing.cancelAndJoin()
            val taking =
                launch(start = CoroutineStart.UNDISPATCHED) {
                    assertEquals("made", lane.make({ error("gave back $it") }) { Outcome.ok("made") }.fold({ it }, { error("$it") }))
                }
            threads.runOne()
            taking.join()
        }

    @Test
    fun aCallerCancelledWhileItsCloseRunsGetsTheAnswer() =
        runTest {
            val threads = HeldLane()
            val lane = FileLane(threads, capacity = 1)
            val got = ArrayList<String>()
            val closing =
                launch(start = CoroutineStart.UNDISPATCHED) {
                    got += lane.always { Outcome.ok("closed") }.fold({ it }, { error("$it") })
                }
            threads.runOne()
            closing.cancelAndJoin()
            assertEquals(listOf("closed"), got)
        }

    private class NeverAnswers : ReadScope {
        override val bufferFactory: BufferFactory get() = BufferPool.io
        override val path: FilePath = FilePath.of("/x").fold({ it }, { error("$it") })

        override suspend fun size(): Outcome<ByteCount, Failure> = Outcome.ok(1.bytes)

        override suspend fun read(
            at: FilePosition,
            into: WriteBuffer,
        ): Outcome<ReadAt, Failure> = awaitCancellation()

        override suspend fun close(): Outcome<Unit, Failure> = Outcome.Ok
    }

    @Test
    fun aReaderCancelledInAReadGivesItsChunkBack() =
        runTest {
            val memory = CountingMemory()
            val reading = launch(start = CoroutineStart.UNDISPATCHED) { NeverAnswers().reader(memory = memory).readEach { } }
            assertEquals(1, memory.out)
            reading.cancelAndJoin()
            assertEquals(0, memory.out)
        }
}
