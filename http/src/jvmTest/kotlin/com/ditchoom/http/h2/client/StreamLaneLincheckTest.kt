@file:OptIn(
    com.ditchoom.sansio.ExperimentalSansIoApi::class,
    com.ditchoom.http.ExperimentalHttpApi::class,
    com.ditchoom.http.InternalHttpApi::class,
    com.ditchoom.io.InternalIoApi::class,
    com.ditchoom.transport.InternalSocketApi::class,
    com.ditchoom.sansio.EngineApi::class,
)

package com.ditchoom.http.h2.client

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.BufferWrapper
import com.ditchoom.buffer.ByteCount
import com.ditchoom.buffer.ByteOrder
import com.ditchoom.buffer.InternalBufferApi
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.managed
import com.ditchoom.outcome.End
import com.ditchoom.outcome.EndCode
import com.ditchoom.outcome.Failure
import com.ditchoom.outcome.Outcome
import com.ditchoom.sansio.Fields
import org.jetbrains.lincheck.LincheckAssertionError
import org.jetbrains.lincheck.datastructures.ModelCheckingOptions
import org.jetbrains.lincheck.datastructures.Operation
import org.jetbrains.lincheck.datastructures.Validate
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicInteger
import kotlin.coroutines.Continuation
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.coroutines.startCoroutine
import kotlin.test.Test
import kotlin.test.assertFailsWith

/**
 * One request stream over the real [StreamLane]: the connection's lane brings the answer and its end, a caller waits for the answer, and
 * another gives the stream up. Whatever the order: the copies of the head, of the trailers and of the request's own fields are freed once
 * each, and whoever waits for the answer is told.
 *
 * [LeavesTheCopyModel] is the control: a lane that does not look, after it left a copy, whether its reader had gone. It must fail.
 */
internal abstract class StreamLaneModel {
    private val made = ConcurrentLinkedQueue<Counted>()
    private val asked = AtomicInteger()
    private val told = AtomicInteger()

    @OptIn(InternalBufferApi::class)
    protected class Counted(
        private val inner: PlatformBuffer,
    ) : PlatformBuffer by inner,
        BufferWrapper {
        val frees = AtomicInteger()

        override fun wrapped(): PlatformBuffer = inner

        override fun freeNativeMemory() {
            frees.incrementAndGet()
        }
    }

    protected val memory =
        object : BufferFactory by BufferFactory.managed() {
            override fun allocate(
                size: ByteCount,
                byteOrder: ByteOrder,
            ): PlatformBuffer = Counted(BufferFactory.managed().allocate(size, byteOrder)).also { made += it }
        }

    protected abstract fun brings()

    protected abstract fun finishes()

    protected abstract fun givesUp()

    protected abstract suspend fun waits()

    @Operation(nonParallelGroup = "lane", runOnce = true)
    fun answers() = brings()

    @Operation(nonParallelGroup = "lane", runOnce = true)
    fun ends() = finishes()

    @Operation
    fun released() = givesUp()

    @Operation(runOnce = true)
    fun response() {
        asked.incrementAndGet()
        val wait: suspend () -> Unit = ::waits
        wait.startCoroutine(
            object : Continuation<Unit> {
                override val context: CoroutineContext get() = EmptyCoroutineContext

                override fun resumeWith(result: Result<Unit>) {
                    result.getOrThrow()
                    told.incrementAndGet()
                }
            },
        )
    }

    @Validate
    fun eachCopyIsFreedOnceAndTheReaderIsTold() {
        givesUp()
        check(made.all { it.frees.get() == 1 }) { "frees: ${made.map { it.frees.get() }}" }
        check(told.get() == asked.get()) { "the reader waits for ever" }
    }
}

internal abstract class RealStreamLaneModel : StreamLaneModel() {
    protected val lane: StreamLane = laneOver(memory)

    override fun givesUp() = lane.release()

    override suspend fun waits() {
        val answer: Outcome<Http2Response, Failure> = lane.response { }
        answer.let { }
    }
}

internal class AnsweredStreamLaneModel : RealStreamLaneModel() {
    override fun brings() = lane.head(OkHead)

    override fun finishes() {
        val trailers = oneField(BufferFactory.managed())
        lane.ended(End.PeerFinished, trailers)
    }
}

/** The connection ends before the answer came. */
internal class CutStreamLaneModel : RealStreamLaneModel() {
    override fun brings() = Unit

    override fun finishes() {
        lane.ended(End.PeerReset(EndCode.None), Fields.Empty)
        lane.gone(End.PeerReset(EndCode.None))
    }
}

internal class LeavesTheCopyModel : StreamLaneModel() {
    private val copies = ConcurrentLinkedQueue<PlatformBuffer>()

    private fun leaves() {
        copies += memory.allocate(8.bytes)
    }

    override fun brings() = leaves()

    override fun finishes() = leaves()

    private val given = AtomicInteger()

    override fun givesUp() {
        if (given.getAndSet(1) != 0) return
        while (true) (copies.poll() ?: break).freeNativeMemory()
    }

    override suspend fun waits() = Unit
}

private fun options() =
    ModelCheckingOptions()
        .iterations(0)
        .invocationsPerIteration(3_000)
        .addCustomScenario {
            parallel {
                thread {
                    actor(StreamLaneModel::answers)
                    actor(StreamLaneModel::ends)
                }
                thread { actor(StreamLaneModel::response) }
                thread { actor(StreamLaneModel::released) }
            }
        }

class StreamLaneLincheckTest {
    @Test
    fun theCopiesOfAnAnswerAreFreedOnce() = options().check(AnsweredStreamLaneModel::class.java)

    @Test
    fun aReaderOfACutStreamIsTold() = options().check(CutStreamLaneModel::class.java)
}

class LeavesTheCopyLincheckTest {
    @Test
    fun aCopyLeftForAReaderThatHasGoneIsCaught() {
        assertFailsWith<LincheckAssertionError> { options().check(LeavesTheCopyModel::class.java) }.let { }
    }
}
