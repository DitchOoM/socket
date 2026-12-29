@file:OptIn(com.ditchoom.sansio.ExperimentalSansIoApi::class, com.ditchoom.io.InternalIoApi::class)

package com.ditchoom.io

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.codec.DecodeContext
import com.ditchoom.buffer.codec.Decoder
import com.ditchoom.buffer.codec.FrameDetector
import com.ditchoom.buffer.codec.FrameSize
import com.ditchoom.buffer.managed
import com.ditchoom.buffer.stream.StreamProcessor
import com.ditchoom.io.decode.LoopFrameAsk
import com.ditchoom.sansio.Clock
import com.ditchoom.sansio.Nanos
import kotlinx.coroutines.awaitCancellation
import org.jetbrains.lincheck.datastructures.ModelCheckingOptions
import org.jetbrains.lincheck.datastructures.Operation
import org.jetbrains.lincheck.datastructures.Validate
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test

/**
 * [LoopFrameAsk] between the thread that reads (it offers each chunk it reads while a reader waits) and the reader (it arms, finds
 * the answer once the loop delivered, and disarms), model checked. The chunks are all the same size, so a value taken for a frame
 * other than the one the reader's wait began with would pass a size check: each wait brings a decoder of its own, which decodes one frame
 * and no more, and the value the reader takes is that frame's.
 *
 * The clock stands still. The ask times each decode to choose the thread of the next, and a real clock would make that choice another one
 * when the checker runs the same order again.
 */
class LoopFrameAskModel {
    private object StillClock : Clock {
        override fun now(): Nanos = Nanos(0)

        override suspend fun sleepUntil(time: Nanos) = awaitCancellation()
    }

    /** The decoder of one wait, and what it decoded. */
    private class Wait : Decoder<Int> {
        val decoded = ConcurrentLinkedQueue<Int>()

        override fun decode(
            buffer: ReadBuffer,
            context: DecodeContext,
        ): Int {
            buffer.readInt()
            return buffer.readInt().also { decoded += it }
        }
    }

    private val ask = LoopFrameAsk(clock = StillClock)
    private val waits = ConcurrentLinkedQueue<Wait>()
    private val wrong = ConcurrentLinkedQueue<String>()
    private val seq = AtomicInteger()
    private val delivered = AtomicInteger()

    private val framing =
        object : FrameDetector {
            override fun frameSize(
                stream: StreamProcessor,
                baseOffset: Int,
            ): FrameSize = FrameSize.declared(0, 8L)
        }

    /** The thread that reads: one chunk, offered, then delivered (the reader's resume follows the delivery). */
    @Operation(nonParallelGroup = LOOP)
    fun chunk() {
        val value = seq.incrementAndGet()
        val bytes = BufferFactory.managed().allocate(8.bytes)
        bytes.writeInt(8)
        bytes.writeInt(value)
        bytes.resetForRead()
        ask.offer(bytes).let { }
        delivered.set(value)
    }

    /** The reader: a wait that returned after a delivery takes the loop's value; a wait nothing was delivered to just lets go. */
    @Operation(nonParallelGroup = READER)
    fun waitForFrame() {
        val wait = Wait()
        waits += wait
        val before = delivered.get()
        ask.arm(wait, framing, bound = 64)
        if (delivered.get() > before && ask.answer == LoopFrameAsk.Answer.Decoded) {
            val value = ask.takeValue()
            if (value != wait.decoded.firstOrNull()) wrong += "took $value of ${wait.decoded}"
        }
        ask.disarm()
    }

    @Validate
    fun eachWaitGetsItsOwnFrameAndNoSecondOne() {
        check(wrong.isEmpty()) { "$wrong" }
        check(waits.all { it.decoded.size <= 1 }) { "a wait was given more than one frame: ${waits.map { it.decoded }}" }
    }

    companion object {
        const val LOOP = "loop"
        const val READER = "reader"
    }
}

class LoopFrameAskLincheckTest {
    @Test
    fun theAskHandsTheReaderTheFirstFrameNeverALaterOne() {
        ModelCheckingOptions()
            .iterations(0)
            .invocationsPerIteration(20_000)
            .addCustomScenario {
                parallel {
                    thread {
                        actor(LoopFrameAskModel::chunk)
                        actor(LoopFrameAskModel::chunk)
                        actor(LoopFrameAskModel::chunk)
                    }
                    thread {
                        actor(LoopFrameAskModel::waitForFrame)
                        actor(LoopFrameAskModel::waitForFrame)
                    }
                }
            }.addCustomScenario {
                parallel {
                    thread { actor(LoopFrameAskModel::chunk) }
                    thread { actor(LoopFrameAskModel::waitForFrame) }
                }
            }.check(LoopFrameAskModel::class.java)
    }
}
