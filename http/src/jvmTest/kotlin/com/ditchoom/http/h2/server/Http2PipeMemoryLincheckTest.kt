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
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertFailsWith

/**
 * Streams that join in the connection's one pool while it is being emptied by the connection's end, model checked over the real
 * [PipeMemory]: [join] takes a buffer, writes its own mark, reads it back and gives the buffer back; [end] is the connection ending.
 * [Validate]: no join ever read a mark another wrote, whatever order the pool's takes, give-backs and the trim met in.
 *
 * [GivesBackTwiceModel] is the control: a join that gives its buffer back twice, so two streams can hold one buffer. It MUST fail.
 */
abstract class PipeMemoryModel {
    private val marks = AtomicInteger()
    private val crossed = AtomicBoolean()
    private val memory = PipeMemory(BufferFactory.managed())
    private val staging = Staging(memory.factory)

    protected abstract fun giveBack(
        staging: Staging,
        buffer: com.ditchoom.buffer.PlatformBuffer,
    )

    @Operation
    fun join() {
        val mark = marks.incrementAndGet().toByte()
        val buffer = staging.take(16)
        buffer.writeByte(mark)
        buffer.position(0)
        if (buffer.readByte() != mark) crossed.set(true)
        giveBack(staging, buffer)
    }

    @Operation
    fun end() = memory.ended()

    @Validate
    fun noStreamReadAnotherStreamsBytes() = check(!crossed.get()) { "a stream read a mark that another stream wrote" }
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
