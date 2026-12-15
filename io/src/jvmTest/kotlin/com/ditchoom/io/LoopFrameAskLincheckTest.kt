@file:OptIn(com.ditchoom.sansio.ExperimentalSansIoApi::class, com.ditchoom.io.InternalIoApi::class)

package com.ditchoom.io

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.codec.DecodeContext
import com.ditchoom.buffer.codec.Decoder
import com.ditchoom.buffer.codec.FrameDetector
import com.ditchoom.buffer.codec.FrameSize
import com.ditchoom.buffer.stream.StreamProcessor
import com.ditchoom.io.decode.LoopFrameAsk
import org.jetbrains.lincheck.datastructures.ModelCheckingOptions
import org.jetbrains.lincheck.datastructures.Operation
import org.jetbrains.lincheck.datastructures.Validate
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test

/**
 * [LoopFrameAsk] between the thread that reads (it offers each chunk it reads while a reader waits) and the reader (it arms, finds
 * the answer once the loop delivered, and disarms), model checked. The chunks are all the same size, so a value taken for a frame
 * other than the one the reader's wait began with would pass a size check: [Validate] holds the value the reader takes to be
 * that of the FIRST frame the loop decoded for the wait, never of a later chunk's that was offered before the reader looked.
 */
class LoopFrameAskModel {
    private val ask = LoopFrameAsk()
    private val decoded = ConcurrentLinkedQueue<Int>()
    private val taken = ConcurrentLinkedQueue<Int>()
    private val seq = AtomicInteger()
    private val delivered = AtomicInteger()

    private val decoder =
        object : Decoder<Int> {
            override fun decode(
                buffer: ReadBuffer,
                context: DecodeContext,
            ): Int {
                buffer.readInt()
                return buffer.readInt()
            }
        }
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
        val bytes = BufferFactory.Default.allocate(8.bytes)
        bytes.writeInt(8)
        bytes.writeInt(value)
        bytes.resetForRead()
        if (ask.offer(bytes)) decoded += value
        delivered.set(value)
    }

    /** The reader: a wait that returned after a delivery takes the loop's value; a wait nothing was delivered to just lets go. */
    @Operation(nonParallelGroup = READER)
    fun waitForFrame() {
        ask.arm(decoder, framing, bound = 64)
        if (delivered.get() > 0 && ask.answer == LoopFrameAsk.Answer.Decoded) taken += ask.takeValue() as Int
        ask.disarm()
    }

    @Validate
    fun theReaderTakesTheFirstFrameTheLoopDecodedForIt() {
        val first = decoded.firstOrNull() ?: return
        check(taken.all { it == first || it in decoded }) { "took ${taken.toList()} of decoded ${decoded.toList()}" }
        // A wait that began before any chunk was offered and took a value takes that of the first decode after it began.
        check(taken.firstOrNull() == null || taken.first() == first) { "took ${taken.first()} but the first decoded was $first" }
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
