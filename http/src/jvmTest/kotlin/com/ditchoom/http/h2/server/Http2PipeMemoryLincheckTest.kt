@file:OptIn(com.ditchoom.io.InternalIoApi::class)

package com.ditchoom.http.h2.server

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.managed
import com.ditchoom.http.h2.PipeMemory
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
 * [PipeMemory]: [join] takes a buffer, holds it (no other join may hold it too) and gives it back; [end] is the connection ending.
 * [Validate]: no two joins ever held one buffer, whatever order the pool's takes, give-backs and the trim met in.
 *
 * [GivesBackTwiceModel] is the control: a join that gives its buffer back twice, so two streams can hold one buffer. It MUST fail.
 */
abstract class PipeMemoryModel {
    private val holding = ConcurrentHashMap.newKeySet<Int>()
    private val crossed = AtomicBoolean()
    private val memory = PipeMemory(BufferFactory.managed())
    private val staging = Staging(memory.factory)

    protected abstract fun giveBack(
        staging: Staging,
        buffer: com.ditchoom.buffer.PlatformBuffer,
    )

    @Operation
    fun join() {
        val buffer = staging.take(16)
        val id = System.identityHashCode(buffer)
        // Two streams holding one buffer at once is one writing over the other's bytes.
        if (!holding.add(id)) crossed.set(true)
        holding.remove(id)
        giveBack(staging, buffer)
    }

    @Operation
    fun end() = memory.ended()

    @Validate
    fun noBufferWasHeldByTwoStreams() = check(!crossed.get()) { "two streams held one staging buffer at once" }
}

class RealPipeMemoryModel : PipeMemoryModel() {
    override fun giveBack(
        staging: Staging,
        buffer: com.ditchoom.buffer.PlatformBuffer,
    ) = staging.giveBack(buffer)
}

class GivesBackTwiceModel : PipeMemoryModel() {
    override fun giveBack(
        staging: Staging,
        buffer: com.ditchoom.buffer.PlatformBuffer,
    ) {
        staging.giveBack(buffer)
        staging.giveBack(buffer)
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

class GivesBackTwiceLincheckTest {
    @Test
    fun aBufferGivenBackTwiceIsCaught() {
        assertFailsWith<LincheckAssertionError> { options().check(GivesBackTwiceModel::class.java) }
    }
}
