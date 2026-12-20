package com.ditchoom.io.chunk

import com.ditchoom.buffer.ReadBuffer
import java.lang.management.ManagementFactory
import kotlin.test.Test
import kotlin.test.assertTrue

/**
 * What one write costs to make. A TCP write that must wait makes one write object (a timed write, a suspended write) per
 * operation, and an echo makes two, so every byte of [PendingWrite] is paid twice per round trip: the write's state and
 * how its caller gave up on it share one atomic word (an atomic is 16 B), not two. Measured as a TCP echo's allocation
 * per operation grew by 50 B and a burst's by 25 B when a second atomic was added to every write (alpha09 candidate).
 * 88 B here (104 B with the second atomic). Objects are kept in an array so escape analysis cannot remove them; `jvmAllocationC1Test` runs this with C2 off.
 */
class PendingWriteAllocationTest {
    private val threads = ManagementFactory.getThreadMXBean() as com.sun.management.ThreadMXBean

    private class Plain(
        override val buffer: ReadBuffer,
    ) : PendingWrite() {
        override fun written() = Unit

        override fun failed(cause: Throwable) = Unit
    }

    @Test
    fun aWriteCostsNoMoreThanItsObjectAndItsTwoAtomics() {
        val kept = arrayOfNulls<PendingWrite>(COUNT)
        val buffer = ReadBuffer.EMPTY_BUFFER
        repeat(WARM_UP) { for (i in 0 until COUNT) kept[i] = Plain(buffer) }
        val id = Thread.currentThread().threadId()
        val perWrite =
            List(ROUNDS) {
                val before = threads.getThreadAllocatedBytes(id)
                for (i in 0 until COUNT) kept[i] = Plain(buffer)
                (threads.getThreadAllocatedBytes(id) - before) / COUNT
            }
        println("[pending write allocation] ${perWrite.joinToString()} B per write")
        assertTrue(
            perWrite.min() <= MAX_BYTES_PER_WRITE,
            "a write costs ${perWrite.min()} B to make, over $MAX_BYTES_PER_WRITE B: $perWrite",
        )
    }

    private companion object {
        const val COUNT = 10_000
        const val WARM_UP = 5
        const val ROUNDS = 8
        const val MAX_BYTES_PER_WRITE = 88L
    }
}
