package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.BufferWrapper
import com.ditchoom.buffer.ByteCount
import com.ditchoom.buffer.InternalBufferApi
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.WriteBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.codec.EncodeContext
import com.ditchoom.buffer.codec.Encoder
import com.ditchoom.buffer.codec.WireSize
import com.ditchoom.buffer.managed
import com.ditchoom.quic.quiche.LincheckBudget
import com.ditchoom.quic.quiche.core.stream.WriteEnd
import org.jetbrains.lincheck.LincheckAssertionError
import org.jetbrains.lincheck.datastructures.ModelCheckingOptions
import org.jetbrains.lincheck.datastructures.Operation
import org.jetbrains.lincheck.datastructures.Validate
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertFailsWith

/**
 * A chunk of the encode model, over a small heap buffer: its id is its address's high bits, so the loop can name the chunk
 * it reads. A write, a seek or a limit set on it after it went back counts as a touch after free.
 */
@OptIn(InternalBufferApi::class)
class EncodeCell(
    val id: Long,
    capacity: Int,
    private val violations: AtomicInteger,
    private val inner: PlatformBuffer = BufferFactory.managed().allocate(capacity.bytes),
) : PlatformBuffer by inner,
    BufferWrapper {
    override fun wrapped(): PlatformBuffer = inner

    val frees = AtomicInteger()

    private fun touched() {
        if (frees.get() != 0) violations.incrementAndGet()
    }

    override fun position(newPosition: Int) {
        touched()
        inner.position(newPosition)
    }

    override fun setLimit(limit: Int) {
        touched()
        inner.setLimit(limit)
    }

    override fun writeByte(byte: Byte): WriteBuffer {
        touched()
        inner.writeByte(byte)
        return this
    }

    override fun set(
        index: Int,
        byte: Byte,
    ): WriteBuffer {
        touched()
        inner[index] = byte
        return this
    }
}

/** One value of the model: its bytes, each a number no other byte of the run has. */
class EncodeValue(
    val bytes: ByteArray,
)

/**
 * Writes a value as a codec with a length it patches in does: a placeholder first, then the rest, then the first byte
 * written again at the value's start. [stated] is the size it states; [failing] throws after the first byte.
 */
class EncodeModelEncoder(
    private val stated: Boolean,
    private val failing: Boolean,
) : Encoder<EncodeValue> {
    override fun encode(
        buffer: WriteBuffer,
        value: EncodeValue,
        context: EncodeContext,
    ) {
        val start = buffer.position()
        buffer.writeByte(0)
        if (failing) throw EncoderRefused()
        for (i in 1 until value.bytes.size) buffer.writeByte(value.bytes[i])
        buffer[start] = value.bytes[0]
    }

    override fun wireSize(
        value: EncodeValue,
        context: EncodeContext,
    ): WireSize = if (stated) WireSize.exact(value.bytes.size.bytes) else WireSize.atLeast(ByteCount.ZERO)

    /** The value's own size, so a fresh chunk is the model's smallest and the next value meets its end. */
    override fun sizeHint(
        value: EncodeValue,
        context: EncodeContext,
    ): Int = value.bytes.size
}

/** What the model's failing encoder throws: its own. */
class EncoderRefused : IllegalStateException()

/** How the model's loop reads the head: the bytes the queue answered, or one more, as a loop reading a value still being encoded would. */
enum class LoopReach { Answered, OnePast }

/**
 * [ValueChunks.encodeIn] against the loop: one sender encodes values in place (joining the open chunk; a value that
 * outgrows it going on into fresh chunks published when the encoder returns; an encoder that throws) while the loop
 * hands quiche what waits and may close the queue. The audit, after everything ran, the loop
 * took what was left and the queue closed: quiche was handed exactly the bytes of the values placed, in order, read from
 * the chunks' memory, all of them unless the queue was closed first; every chunk made went back exactly once, and nobody
 * touched a chunk after it went back.
 */
abstract class SendChunksEncodeModel internal constructor(
    private val reach: LoopReach,
) {
    private val ids = AtomicInteger()
    private val contents = AtomicInteger()
    private val cells = ConcurrentHashMap<Long, EncodeCell>()
    private val violations = AtomicInteger()
    private val expected = ConcurrentLinkedQueue<Byte>()
    private val handed = ConcurrentLinkedQueue<Byte>()
    private val shutDown = AtomicInteger()
    private val q = Cells()

    private inner class Cells : ValueChunks() {
        override fun over(
            taken: Long,
            left: Long,
        ) = Unit

        override fun refused(left: Long) = Unit

        override fun free(chunk: ReadBuffer) {
            (chunk as EncodeCell).frees.incrementAndGet()
        }

        override fun addressOf(chunk: ReadBuffer): Long = (chunk as EncodeCell).id shl SHIFT

        override fun fresh(size: Int): PlatformBuffer =
            EncodeCell(ids.incrementAndGet().toLong(), maxOf(size, CHUNK), violations).also { cells[it.id] = it }

        override fun asksFinAt(at: Long) = Unit
    }

    /** One byte, its size found by encoding: joins the open chunk when it has room. */
    @Operation(nonParallelGroup = "sender")
    fun one() = place(1, stated = false, failing = false)

    /** Two bytes, their size stated: placed in the open chunk only when both fit. */
    @Operation(nonParallelGroup = "sender")
    fun two() = place(2, stated = true, failing = false)

    /** Three bytes, their size found by encoding: past a chunk, so spanning two or more. */
    @Operation(nonParallelGroup = "sender")
    fun own() = place(3, stated = false, failing = false)

    /** An encoder that throws after its first byte: nothing of it is placed. */
    @Operation(nonParallelGroup = "sender")
    fun failing() = place(2, stated = false, failing = true)

    private fun place(
        size: Int,
        stated: Boolean,
        failing: Boolean,
    ) {
        val value = EncodeValue(ByteArray(size) { contents.incrementAndGet().toByte() })
        if (q.enter(SendChunks.SENDER) == GateEntry.Closed) return
        try {
            when (q.encodeIn(value, EncodeModelEncoder(stated, failing), WriteEnd.More, wireOf(value, stated))) {
                is Queued.All -> value.bytes.forEach { expected += it }
                else -> Unit
            }
        } catch (_: EncoderRefused) {
            // The encoder's own failure: the queue must be as it was.
        } finally {
            q.leaveFreeing(SendChunks.SENDER)
        }
    }

    @Operation(nonParallelGroup = "loop")
    fun drain() {
        if (q.enter(SendChunks.LOOP) == GateEntry.Closed) return
        take()
        q.leaveFreeing(SendChunks.LOOP)
    }

    @Operation(nonParallelGroup = "loop")
    fun shut() {
        shutDown.incrementAndGet()
        if (q.close() == GateExit.FreeNow) q.freeAll()
    }

    /** Inside the gate: hands quiche the head chunk's bytes, read from its memory; false when nothing waits. */
    private fun take(): Boolean {
        val waiting = q.waiting()
        if (waiting == 0) return false
        val address = q.headAddress()
        val cell = cells.getValue(address shr SHIFT)
        if (cell.frees.get() != 0) violations.incrementAndGet()
        val from = (address and OFFSET).toInt()
        val reading =
            when (reach) {
                LoopReach.Answered -> waiting
                LoopReach.OnePast -> waiting + 1
            }
        for (at in from until from + reading) {
            if (at >= cell.capacity) {
                violations.incrementAndGet()
            } else {
                handed += cell[at]
            }
        }
        q.took(waiting)
        return true
    }

    @Validate
    fun validate() {
        if (q.enter(SendChunks.LOOP) == GateEntry.In) {
            while (take()) Unit
            q.leaveFreeing(SendChunks.LOOP)
        }
        if (q.close() == GateExit.FreeNow) q.freeAll()
        val sent = handed.toList()
        val all = expected.toList()
        check(sent == all.take(sent.size)) { "quiche was handed $sent, not the placed bytes $all in order" }
        check(shutDown.get() != 0 || sent.size == all.size) { "quiche was handed $sent of the placed $all" }
        check(violations.get() == 0) { "a chunk was touched after it went back, or read past its end" }
        check(cells.values.all { it.frees.get() == 1 }) { "a chunk went back ${cells.values.map { it.frees.get() }} times" }
    }

    protected fun options(): ModelCheckingOptions =
        ModelCheckingOptions()
            .sequentialSpecification(SendChunksEncodeSpec::class.java)
            .threads(2)
            .actorsPerThread(3)
            .actorsBefore(1)
            .actorsAfter(0)
            .iterations(LincheckBudget.scaled(40))
            .invocationsPerIteration(LincheckBudget.scaled(3_000))

    private fun wireOf(
        value: EncodeValue,
        stated: Boolean,
    ): Stated = if (stated) Stated.exact(value.bytes.size) else Stated.Unstated

    private companion object {
        const val SHIFT = 16
        const val OFFSET = (1L shl SHIFT) - 1

        /** The smallest chunk the model makes: two bytes, so a second byte joins and a two-byte value outgrows one byte of room. */
        const val CHUNK = 2
    }
}

class SendChunksEncodeLincheckTest : SendChunksEncodeModel(LoopReach.Answered) {
    @Test
    fun theLoopHandsExactlyThePlacedValuesAndEveryChunkGoesBackOnce() {
        options().check(this::class)
    }
}

/** The control: a loop that reads one byte past what the queue answered, into a value still being encoded. The model must catch it. */
class SendChunksEncodeReadingPastLincheckTest : SendChunksEncodeModel(LoopReach.OnePast) {
    @Test
    fun theModelCatchesALoopReadingPastTheCountedBytes() {
        assertFailsWith<LincheckAssertionError> { options().check(this::class) }
    }
}

class SendChunksEncodeSpec {
    fun one() = Unit

    fun two() = Unit

    fun own() = Unit

    fun failing() = Unit

    fun drain() = Unit

    fun shut() = Unit
}
