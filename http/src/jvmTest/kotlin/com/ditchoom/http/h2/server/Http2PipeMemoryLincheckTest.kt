@file:OptIn(com.ditchoom.io.InternalIoApi::class)

package com.ditchoom.http.h2.server

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.managed
import com.ditchoom.http.h2.pipe.PipeMemory
import com.ditchoom.io.chunk.Staging
import org.jetbrains.lincheck.LincheckAssertionError
import org.jetbrains.lincheck.datastructures.ModelCheckingOptions
import org.jetbrains.lincheck.datastructures.Operation
import org.jetbrains.lincheck.datastructures.Validate
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.test.Test
import kotlin.test.assertFailsWith

/**
 * Streams that join in the connection's one pool while it is being emptied by the connection's end, model checked over the real
 * [PipeMemory]: [join] is a stream: opens, takes a buffer, holds it (no other join may hold it too), gives it back and closes, so the last stream's close (which empties the pool) meets another's open and take; [end] is the connection ending.
 * [Validate]: no two joins ever held one buffer, whatever order the pool's takes, give-backs and the trim met in.
 *
 * [UsesAfterGivingBackModel] is the control: a join that is still holding its buffer when it has given it back, so another stream can be handed it. It MUST fail.
 */
abstract class PipeMemoryModel {
    private val holding = ConcurrentHashMap.newKeySet<Int>()
    private val crossed = AtomicBoolean()
    private val memory = PipeMemory(BufferFactory.managed())
    private val staging = Staging(memory.factory)

    /** The join is done with [buffer]: it stops holding it ([holding] loses [id]) and gives it back, in some order. */
    protected abstract fun done(
        staging: Staging,
        buffer: com.ditchoom.buffer.PlatformBuffer,
        id: Int,
    )

    @Operation
    fun join() {
        memory.streamOpened()
        val buffer = staging.take(16)
        val id = System.identityHashCode(buffer)
        // Two streams holding one buffer at once is one writing over the other's bytes.
        if (!holding.add(id)) crossed.set(true)
        done(staging, buffer, id)
    }

    protected fun closed() = memory.streamClosed()

    protected fun release(id: Int) {
        holding.remove(id)
    }

    @Operation
    fun end() = memory.ended()

    @Validate
    fun noBufferWasHeldByTwoStreams() = check(!crossed.get()) { "two streams held one staging buffer at once" }
}

class RealPipeMemoryModel : PipeMemoryModel() {
    override fun done(
        staging: Staging,
        buffer: com.ditchoom.buffer.PlatformBuffer,
        id: Int,
    ) {
        release(id)
        staging.giveBack(buffer)
        closed()
    }
}

class UsesAfterGivingBackModel : PipeMemoryModel() {
    override fun done(
        staging: Staging,
        buffer: com.ditchoom.buffer.PlatformBuffer,
        id: Int,
    ) {
        staging.giveBack(buffer)
        release(id)
        closed()
    }
}

private fun options(): ModelCheckingOptions =
    ModelCheckingOptions()
        .threads(3)
        .actorsPerThread(2)
        .actorsBefore(0)
        .actorsAfter(0)
        .iterations(50)
        .invocationsPerIteration(1000)

class Http2PipeMemoryLincheckTest {
    @Test
    fun noStreamReadsBytesAnotherWroteWhateverOrderTheJoinsAndTheEndMeet() {
        options().check(RealPipeMemoryModel::class.java)
    }
}

class UsesAfterGivingBackLincheckTest {
    @Test
    fun aBufferStillHeldAfterItWasGivenBackIsCaught() {
        assertFailsWith<LincheckAssertionError> { options().check(UsesAfterGivingBackModel::class.java) }
    }
}
