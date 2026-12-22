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
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.yield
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

    /**
     * A peer that reads nothing lets writes pile up behind one that waits. Once it reads, they leave in as few system calls as the transport
     * makes of them, however many there are: a transport whose work on a gather goes one call deeper for each write ends the process there.
     */
    @Test
    @JupiterTest
    fun thousandsOfWritesThatWaitedForThePeerAllArriveInOrder() =
        with(MemoryKind.PooledHeap) { pair ->
            onSmallStack {
                val large = launch { PayloadKind.Heap.lend(ByteArray(LARGE)) { pair.left.write(it).mustSucceed() } }
                yield()
                val small =
                    List(SMALL_WRITES) { n ->
                        val kind = if (n % 2 == 0) PayloadKind.Heap else PayloadKind.Native
                        launch { kind.lend(numbered(n)) { pair.left.write(it).mustSucceed() } }
                    }
                // Each has asked before the peer reads its first byte.
                yield()
                val finished =
                    launch {
                        large.join()
                        small.joinAll()
                        pair.left.closeWrite().mustSucceed()
                    }
                var read = 0
                val tail = ByteArray(SMALL_WRITES * NUMBER_BYTES)
                pair.right.readEach {
                    // The large write is only there to be waited for: its bytes are counted.
                    val waitedFor = minOf(remaining, maxOf(LARGE - read, 0))
                    skip(waitedFor)
                    read += waitedFor
                    while (remaining > 0) {
                        val byte = readByte()
                        val at = read++ - LARGE
                        if (at in tail.indices) tail[at] = byte
                    }
                }
                finished.join()
                assertEquals(LARGE + tail.size, read, "bytes that arrived")
                val expected = (0 until SMALL_WRITES).flatMap { numbered(it).asList() }.toByteArray()
                assertContentEquals(expected, tail, "the small writes, in the order they were made")
            }
        }

    /** [n], as the bytes of one small write. */
    private fun numbered(n: Int): ByteArray = ByteArray(NUMBER_BYTES) { (n shr (8 * it)).toByte() }

    private fun everyPayloadOn(kind: MemoryKind) =
        with(kind) { pair ->
            carries(kind, pair.left, pair.right)
            carries(kind, pair.right, pair.left)
        }

    /** [body] on a fresh pair over memory of [kind], which is whole again once the pair is closed. */
    private fun with(
        kind: MemoryKind,
        body: suspend (BidiPair) -> Unit,
    ) = kind.memory().let { memory ->
        val made = pairs(memory.factory)
        val closed =
            object : ContractFactory<BidiPair> {
                override suspend fun create(): BidiPair = made.create()

                override suspend fun dispose() {
                    made.dispose()
                    memory.assertHome()
                }
            }
        runContractTest(closed) { body(closed.create()) }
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
        /** More than any system's socket buffers take while nobody reads. */
        const val LARGE = 8 * 1024 * 1024

        /** Twice what a transport puts into one system call. */
        const val SMALL_WRITES = 2_048
        const val NUMBER_BYTES = 4
        const val BUILT = "built in place"

        /** One that fits any buffer, one larger than a pool's. */
        val SIZES = listOf(5, 20_000)
    }
}
