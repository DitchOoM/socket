package com.ditchoom.quic.quiche.core.conn

import com.ditchoom.buffer.writeBytes
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.ManagedMemoryAccess
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.managed
import com.ditchoom.buffer.managedMemoryAccess
import com.ditchoom.quic.Bytes
import com.ditchoom.quic.network
import com.ditchoom.quic.quiche.LincheckBudget
import com.ditchoom.quic.quiche.core.life.ConnEnd
import com.ditchoom.quic.quiche.core.observe.ConnCounts
import com.ditchoom.quic.quiche.core.testing.VirtualClock
import org.jetbrains.lincheck.datastructures.ModelCheckingOptions
import org.jetbrains.lincheck.datastructures.Operation
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test

/**
 * Three senders encoding one shared value into a datagram queue while the connection takes and gives back slots, model
 * checked: in every interleaving each datagram carries the whole value, the value's position and limit are never
 * written, and a slot, with the writer made for its memory, encodes for one holder at a time. The value keeps its
 * position in a plain field, so the model checker can switch threads at every read and write of it, and lends its heap
 * array, which the encode reads in place; slot bytes are read back through the buffer, since the model checker does not
 * take raw reads.
 */
class DatagramSharedValueLincheckTest {
    private val counts = ConnCounts()
    private val queue = DatagramQueue(BOUND, Overflow.RefuseNew, BufferFactory.network(), VirtualClock(), counts, SLACK)
    private val value = FieldPositioned(heap(VALUE))
    private val queued = AtomicInteger()
    private val violations = AtomicInteger()
    private var taken = 0

    @Operation(nonParallelGroup = "sender0")
    fun send0() = send()

    @Operation(nonParallelGroup = "sender1")
    fun send1() = send()

    @Operation(nonParallelGroup = "sender2")
    fun send2() = send()

    /** The connection takes the oldest datagram, checks it, and gives its slot back. */
    @Operation(nonParallelGroup = "connection")
    fun takeRelease() {
        when (val head = queue.take()) {
            is DatagramSlot -> release(head)
            is Head.Empty -> Unit
        }
    }

    /** After everything: every queued datagram carried the whole value, and the value is as it was. */
    @Operation(nonParallelGroup = "connection")
    fun audit(): Boolean {
        while (true) {
            when (val head = queue.take()) {
                is DatagramSlot -> release(head)
                is Head.Empty -> break
            }
        }
        if (taken != queued.get()) violations.incrementAndGet()
        if (value.writes != 0 || value.position() != 0 || value.limit() != VALUE.size) violations.incrementAndGet()
        queue.close(ConnEnd.Released)
        return violations.get() == 0
    }

    private fun send() {
        when (queue.offer(value, Bytes, ROOM)) {
            is Offered.Queued -> queued.incrementAndGet()
            is Offered.Full, is Offered.Contended -> Unit
            is Offered.TooLarge, is Offered.NoMemory, is QueueLife.Closed -> violations.incrementAndGet()
        }
    }

    private fun release(slot: DatagramSlot) {
        val bytes = (slot.memory as SlotMemory.Made).bytes.owner
        if (slot.length != VALUE.size || (0 until slot.length).any { bytes[it] != VALUE[it] }) violations.incrementAndGet()
        taken++
        queue.done(slot)
        queue.left(1)
    }

    @Test
    fun everyDatagramCarriesTheWholeSharedValueInEveryInterleaving() {
        ModelCheckingOptions()
            .sequentialSpecification(SharedValueSpec::class.java)
            .addCustomScenario {
                parallel {
                    thread {
                        actor(DatagramSharedValueLincheckTest::send0)
                        actor(DatagramSharedValueLincheckTest::send0)
                    }
                    thread {
                        actor(DatagramSharedValueLincheckTest::send1)
                        actor(DatagramSharedValueLincheckTest::send1)
                    }
                    thread {
                        actor(DatagramSharedValueLincheckTest::send2)
                    }
                    thread {
                        actor(DatagramSharedValueLincheckTest::takeRelease)
                        actor(DatagramSharedValueLincheckTest::takeRelease)
                    }
                }
                post { actor(DatagramSharedValueLincheckTest::audit) }
            }.iterations(0)
            .invocationsPerIteration(LincheckBudget.scaled(3_000))
            .check(this::class)
    }

    /** A heap buffer whose position is a plain field here, its writes counted, read and written where the model checker sees it. */
    private class FieldPositioned(
        private val inner: PlatformBuffer,
    ) : ReadBuffer by inner,
        ManagedMemoryAccess by checkNotNull(inner.managedMemoryAccess) {
        private var at = inner.position()
        var writes = 0

        override fun position(): Int = at

        override fun position(newPosition: Int) {
            writes++
            at = newPosition
        }

        override fun setLimit(limit: Int) {
            writes++
            inner.setLimit(limit)
        }

        override fun remaining(): Int = limit() - at

        override fun hasRemaining(): Boolean = at < limit()

        override fun readByte(): Byte = inner[at].also { position(at + 1) }
    }

    private companion object {
        val VALUE = byteArrayOf(0x7f, 0x11, 0x22, 0x33, 1, 2, 3)
        const val BOUND = 2
        const val SLACK = 1
        const val ROOM = 1200

        fun heap(bytes: ByteArray): PlatformBuffer =
            BufferFactory.managed().allocate(bytes.size.bytes).apply {
                writeBytes(bytes)
                resetForRead()
            }
    }
}

/** What every operation promises to a caller: nothing observable but that [DatagramSharedValueLincheckTest.audit] holds. */
class SharedValueSpec {
    fun send0() = Unit

    fun send1() = Unit

    fun send2() = Unit

    fun takeRelease() = Unit

    fun audit(): Boolean = true
}
