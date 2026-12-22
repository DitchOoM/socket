package com.ditchoom.io.testkit.contract

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.writeText
import com.ditchoom.io.BidiStream
import com.ditchoom.io.readEach
import com.ditchoom.io.testkit.JupiterTest
import com.ditchoom.io.testkit.edge.MemoryKind
import com.ditchoom.io.testkit.edge.PayloadKind
import com.ditchoom.io.write
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals

/**
 * What a [com.ditchoom.io.BidiStream] does whatever memory it is given and whatever it is given to send: every byte arrives, once and in order,
 * the caller's buffer is taken up to its limit and not beyond, and once the stream is closed a pool it was given is full again.
 *
 * One test per [MemoryKind], each sending every [PayloadKind] both ways over one connection, small and larger than a pool's buffer. An engine
 * subclasses it with [pairs]: its pairs of streams, both ends configured with the factory given.
 */
abstract class BufferKindsContract(
    private val pairs: (BufferFactory) -> ContractFactory<BidiPair>,
) {
    @Test
    @JupiterTest
    fun everyPayloadOnNativeMemory() = everyPayloadOn(MemoryKind.Native)

    @Test
    @JupiterTest
    fun everyPayloadOnHeapMemory() = everyPayloadOn(MemoryKind.Heap)

    @Test
    @JupiterTest
    fun everyPayloadOnAPoolOfNativeMemory() = everyPayloadOn(MemoryKind.PooledNative)

    @Test
    @JupiterTest
    fun everyPayloadOnAPoolOfHeapMemory() = everyPayloadOn(MemoryKind.PooledHeap)

    private fun everyPayloadOn(kind: MemoryKind) =
        kind.memory().let { memory ->
            val made = pairs(memory.factory)
            val closed =
                object : ContractFactory<BidiPair> {
                    override suspend fun create(): BidiPair = made.create()

                    override suspend fun dispose() {
                        made.dispose()
                        memory.assertHome()
                    }
                }
            runContractTest(closed) {
                val pair = closed.create()
                carries(kind, pair.left, pair.right)
                carries(kind, pair.right, pair.left)
            }
        }

    private suspend fun carries(
        memory: MemoryKind,
        from: BidiStream,
        to: BidiStream,
    ) = coroutineScope {
        val arrived =
            async {
                val all = ByteArray(PayloadKind.entries.size * SIZES.sum() + BUILT.length + 1)
                var at = 0
                to.readEach { while (remaining > 0) all[at++] = readByte() }
                all.copyOf(at)
            }
        for (kind in PayloadKind.entries) {
            for (size in SIZES) {
                kind.lend(content(kind, size)) { buffer ->
                    from.write(buffer).mustSucceed()
                    assertEquals(0, buffer.remaining(), "$kind on $memory: the cursor moved past what was sent")
                }
            }
        }
        // Built in the transport's own memory, as a codec's value is.
        from.write { writeText(BUILT) }.mustSucceed()
        from.closeWrite().mustSucceed()
        val got = arrived.await()
        var at = 0
        for (kind in PayloadKind.entries) {
            for (size in SIZES) {
                assertContentEquals(
                    content(kind, size),
                    got.copyOfRange(minOf(at, got.size), minOf(at + size, got.size)),
                    "$size bytes of $kind on $memory",
                )
                at += size
            }
        }
        assertEquals(
            BUILT,
            got.decodeToString(minOf(at, got.size)),
            "what was built in the transport's own memory on $memory, and nothing after it",
        )
    }

    /** Bytes that name their kind and their place, so one of another payload or out of order is seen. */
    private fun content(
        kind: PayloadKind,
        size: Int,
    ): ByteArray = ByteArray(size) { ((it * 31 + it / 251 + kind.ordinal * 41) % 127).toByte() }

    private companion object {
        const val BUILT = "built in place"

        /** One that fits any buffer, one larger than a pool's. */
        val SIZES = listOf(5, 20_000)
    }
}
