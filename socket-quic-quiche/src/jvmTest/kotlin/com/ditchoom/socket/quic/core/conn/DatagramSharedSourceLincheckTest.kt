package com.ditchoom.socket.quic.core.conn

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.ManagedMemoryAccess
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.managed
import com.ditchoom.buffer.managedMemoryAccess
import com.ditchoom.socket.quic.LincheckBudget
import com.ditchoom.socket.quic.core.testing.VirtualClock
import com.ditchoom.socket.quic.network
import org.jetbrains.lincheck.datastructures.ModelCheckingOptions
import org.jetbrains.lincheck.datastructures.Operation
import kotlin.test.Test

/**
 * Two senders filling their own datagram slots from one shared prefix without an address, model checked: in every
 * interleaving each slot carries the whole prefix then its sender's payload, as it does when the two run one after the
 * other. The prefix keeps its position in a plain field, so the model checker can switch threads at every read and
 * write of it, and lends its heap array: the model checker cannot follow the byte-by-index copy's raw stores, which
 * [DatagramSharedSourceTests] forces instead.
 */
class DatagramSharedSourceLincheckTest {
    private val clock = VirtualClock()
    private val prefix = FieldPositioned(heap(PREFIX))
    private val payloads = arrayOf(heap(FIRST), heap(SECOND))
    private val slots = Array(2) { DatagramSlot(it) }
    private val memory =
        Array(2) { sender -> slots[sender].ready(BufferFactory.network(), PREFIX.size + MAX_PAYLOAD) as SlotMemory.Made }

    @Operation(nonParallelGroup = "sender0")
    fun fill0(): String = fill(0)

    @Operation(nonParallelGroup = "sender1")
    fun fill1(): String = fill(1)

    private fun fill(sender: Int): String {
        val payload = payloads[sender]
        slots[sender].fill(memory[sender], clock, prefix, PREFIX.size, payload, payload.remaining())
        // Read back through the buffer, not by address: the model checker does not take raw reads.
        val bytes = memory[sender].bytes.owner
        return (0 until slots[sender].length).joinToString(",") { bytes[it].toString() }
    }

    @Test
    fun eachSenderCarriesTheWholeSharedPrefixInEveryInterleaving() {
        ModelCheckingOptions()
            .addCustomScenario {
                parallel {
                    thread { actor(DatagramSharedSourceLincheckTest::fill0) }
                    thread { actor(DatagramSharedSourceLincheckTest::fill1) }
                }
            }.iterations(0)
            .invocationsPerIteration(LincheckBudget.scaled(3_000))
            .check(this::class)
    }

    /** A heap buffer whose position is a plain field here, read and written where the model checker sees it. */
    private class FieldPositioned(
        private val inner: PlatformBuffer,
    ) : ReadBuffer by inner,
        ManagedMemoryAccess by checkNotNull(inner.managedMemoryAccess) {
        private var at = inner.position()

        override fun position(): Int = at

        override fun position(newPosition: Int) {
            at = newPosition
        }

        override fun remaining(): Int = limit() - at

        override fun hasRemaining(): Boolean = at < limit()

        override fun readByte(): Byte = inner[at].also { at++ }

        override fun readByteArray(size: Int): ByteArray = ByteArray(size) { inner[at + it] }.also { at += size }
    }

    private companion object {
        val PREFIX = byteArrayOf(0x7f, 0x11, 0x22, 0x33)
        val FIRST = byteArrayOf(1, 2, 3)
        val SECOND = byteArrayOf(9, 8, 7, 6)
        val MAX_PAYLOAD = maxOf(FIRST.size, SECOND.size)

        fun heap(bytes: ByteArray): PlatformBuffer =
            BufferFactory.managed().allocate(bytes.size).apply {
                writeBytes(bytes)
                resetForRead()
            }
    }
}
