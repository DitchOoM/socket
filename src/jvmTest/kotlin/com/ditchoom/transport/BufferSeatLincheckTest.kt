@file:OptIn(InternalSocketApi::class, ExperimentalSansIoApi::class, InternalBufferApi::class)

package com.ditchoom.transport

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.ByteCount
import com.ditchoom.buffer.ByteOrder
import com.ditchoom.buffer.InternalBufferApi
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.managed
import com.ditchoom.sansio.DrainStart
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.Observer
import com.ditchoom.sansio.Watch
import com.ditchoom.sansio.Where
import org.jetbrains.lincheck.LincheckAssertionError
import org.jetbrains.lincheck.datastructures.ModelCheckingOptions
import org.jetbrains.lincheck.datastructures.Operation
import org.jetbrains.lincheck.datastructures.Validate
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertFailsWith

/**
 * A watched connection's buffer is freed on two threads while it is handed to another connection on a third, over the real [BufferSeat]. In
 * every order one of them has it: it is freed once, or handed on and not freed under its new owner.
 *
 * [CountsAfterALookModel] is the control: a buffer that looks whether it was given back, and says so a step later. It must fail.
 */
abstract class BufferSeatModel {
    protected val freed = AtomicInteger()
    protected val handedOn = AtomicInteger()

    protected abstract fun free()

    protected abstract fun handOn()

    @Operation
    fun itIsFreed() = free()

    @Operation(runOnce = true)
    fun itGoesToAnother() = handOn()

    @Validate
    fun oneHasIt() = check(freed.get() + handedOn.get() == 1) { "freed ${freed.get()} times, handed on ${handedOn.get()} times" }
}

class RealBufferSeatModel : BufferSeatModel() {
    private inner class Counted(
        private val under: PlatformBuffer,
    ) : PlatformBuffer by under {
        override fun freeNativeMemory() {
            freed.incrementAndGet()
        }
    }

    private val memory =
        object : BufferFactory by BufferFactory.managed() {
            override fun allocate(
                size: ByteCount,
                byteOrder: ByteOrder,
            ): PlatformBuffer = Counted(BufferFactory.managed().allocate(size, byteOrder))
        }
    private val seat = BufferSeat.of(memory, Watch.of(Observer { }, DrainStart { it.drain() }), Where.Link("tcp"))
    private val buffer = seat.allocate(8.bytes)

    init {
        check(seat is BufferSeat) { "nothing counts this memory" }
    }

    override fun free() = buffer.freeNativeMemory()

    override fun handOn() {
        if (BufferSeat.unseated(buffer) is Counted) handedOn.incrementAndGet()
    }
}

class CountsAfterALookModel : BufferSeatModel() {
    private val back = AtomicInteger()

    override fun free() {
        if (back.get() != 0) return
        back.set(1)
        freed.incrementAndGet()
    }

    override fun handOn() {
        if (back.getAndSet(1) == 0) handedOn.incrementAndGet()
    }
}

private fun options() =
    ModelCheckingOptions()
        .iterations(0)
        .invocationsPerIteration(3_000)
        .addCustomScenario {
            parallel {
                thread { actor(BufferSeatModel::itIsFreed) }
                thread { actor(BufferSeatModel::itIsFreed) }
                thread { actor(BufferSeatModel::itGoesToAnother) }
            }
        }

class BufferSeatLincheckTest {
    @Test
    fun aBufferIsFreedOnceOrHandedOn() = options().check(RealBufferSeatModel::class.java)
}

class CountsAfterALookLincheckTest {
    @Test
    fun aBufferThatLooksFirstIsCaught() {
        val found = assertFailsWith<LincheckAssertionError> { options().check(CountsAfterALookModel::class.java) }
        assertContains(found.stackTraceToString(), "handed on")
    }
}
