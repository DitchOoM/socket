package com.ditchoom.tcp.internal.nio

import com.ditchoom.buffer.BaseJvmBuffer
import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.BufferWrapper
import com.ditchoom.buffer.InternalBufferApi
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.managed
import com.ditchoom.transport.TransportException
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
 * TLS's reader takes a chunk in two reads while the socket closes, over the real [ReadCarry]: whatever the order, a chunk is freed once, by
 * the time both are done, and is not read after.
 *
 * [KeepsAfterTheCloseModel] is the control: a reader that keeps the rest without looking whether the close came. It must fail.
 */
@OptIn(InternalBufferApi::class)
internal abstract class ReadCarryModel {
    protected class Chunk(
        private val inner: PlatformBuffer,
    ) : PlatformBuffer by inner,
        BufferWrapper {
        val frees = AtomicInteger()

        override fun wrapped(): PlatformBuffer = inner

        override fun remaining(): Int = inner.remaining().also { check(frees.get() == 0) { "read after it was freed" } }

        override fun freeNativeMemory() {
            frees.incrementAndGet()
        }
    }

    private val chunks = ConcurrentLinkedQueue<Chunk>()

    protected fun chunk(): PlatformBuffer {
        val bytes = BufferFactory.managed().allocate(4.bytes)
        repeat(4) { bytes.writeByte(it.toByte()) }
        bytes.resetForRead()
        return Chunk(bytes).also { chunks += it }
    }

    protected fun into() = BufferFactory.managed().allocate(2.bytes) as BaseJvmBuffer

    protected abstract suspend fun readOne(): Int

    protected abstract fun closeIt()

    @Operation(nonParallelGroup = "reader")
    fun reads() {
        val read: suspend () -> Int = ::readOne
        read.startCoroutine(
            object : Continuation<Int> {
                override val context: CoroutineContext get() = EmptyCoroutineContext

                override fun resumeWith(result: Result<Int>) {
                    result.onFailure { if (it !is TransportException) throw it }
                }
            },
        )
    }

    @Operation(runOnce = true)
    fun closes() = closeIt()

    @Validate
    fun eachChunkIsFreedOnce() {
        closeIt()
        check(chunks.all { it.frees.get() == 1 }) { "frees: ${chunks.map { it.frees.get() }}" }
    }
}

internal class RealReadCarryModel : ReadCarryModel() {
    private val carry = ReadCarry()

    override suspend fun readOne(): Int = carry.copyInto(into()) { chunk() }

    override fun closeIt() = carry.close()
}

internal class KeepsAfterTheCloseModel : ReadCarryModel() {
    private val kept = ConcurrentLinkedQueue<PlatformBuffer>()
    private val closed = AtomicInteger()

    override suspend fun readOne(): Int {
        if (closed.get() != 0) return 0
        kept += chunk()
        return 0
    }

    override fun closeIt() {
        if (closed.getAndSet(1) != 0) return
        while (true) (kept.poll() ?: break).freeNativeMemory()
    }
}

private fun options() =
    ModelCheckingOptions()
        .iterations(0)
        .invocationsPerIteration(3_000)
        .addCustomScenario {
            parallel {
                thread { repeat(3) { actor(ReadCarryModel::reads) } }
                thread { actor(ReadCarryModel::closes) }
            }
        }

class ReadCarryLincheckTest {
    @Test
    fun whatIsKeptIsFreedOnce() = options().check(RealReadCarryModel::class.java)
}

class KeepsAfterTheCloseLincheckTest {
    @Test
    fun whatIsKeptAfterTheCloseIsCaught() {
        assertFailsWith<LincheckAssertionError> { options().check(KeepsAfterTheCloseModel::class.java) }.let { }
    }
}
