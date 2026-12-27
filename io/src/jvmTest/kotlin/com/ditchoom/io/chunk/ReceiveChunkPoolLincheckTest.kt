@file:OptIn(InternalBufferApi::class)

package com.ditchoom.io.chunk

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.InternalBufferApi
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.managed
import com.ditchoom.buffer.pool.ByteSegments
import com.ditchoom.buffer.pool.isolateSegmentTable
import com.ditchoom.sansio.ExperimentalSansIoApi
import org.jetbrains.lincheck.LincheckAssertionError
import org.jetbrains.lincheck.datastructures.IntGen
import org.jetbrains.lincheck.datastructures.ModelCheckingOptions
import org.jetbrains.lincheck.datastructures.Operation
import org.jetbrains.lincheck.datastructures.Param
import org.jetbrains.lincheck.datastructures.Validate
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicIntegerArray
import java.util.concurrent.atomic.AtomicReference
import java.util.concurrent.atomic.AtomicReferenceArray
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertFailsWith

/**
 * [ReceiveChunkPool], model checked against itself run sequentially: the lane acquires a chunk and keeps a slice of
 * it (two holders), any thread releases either holder, any thread closes. Every memory free checks that nobody still
 * holds the chunk ("never while lent"), and [Validate] checks that no chunk is freed twice and that, once everything
 * is released and the pool is closed, every chunk was freed ("exactly once").
 *
 * [NaiveCloseModel] is the control: a close that pops the free chunks one by one and then sets a closed flag, so a
 * release that read the flag before and pushes after strands its chunk. It MUST fail; if it passes, this check has
 * stopped exploring release-vs-close.
 */
@Param(name = "chunk", gen = IntGen::class, conf = "0:1")
abstract class PoolModel {
    // Every run keeps its slices in a segment table of its own. The process-wide table's free stack, stripe cells and slot
    // generations are atomics a model checker does not rewind, so a table that outlived a run reached the next one half
    // rewound and Lincheck reported "Non-determinism found" about buffer's code, not this model's. The table has its own
    // model check in buffer (ByteSegmentsLincheckTest); here only the chunk pool's interleavings are checked.
    init {
        isolateSegmentTable()
    }

    protected val frees = AtomicIntegerArray(CAPACITY)
    protected val holders = AtomicReferenceArray<Any?>(CAPACITY)
    protected val slices = AtomicReferenceArray<Any?>(CAPACITY)
    protected val closed = AtomicBoolean()

    protected abstract fun lendAndKeep(): String

    /** The lane, which let go of [chunk], reads on into it: whether somebody still held it. */
    protected abstract fun holdsAgain(chunk: Any): Boolean

    protected abstract fun releaseHolder(holder: Any)

    protected abstract fun releaseSlice(slice: Any)

    protected abstract fun closePool()

    protected abstract fun created(): Int

    protected fun freed(index: Int) {
        check(holders.get(index) == null && slices.get(index) == null) { "chunk $index freed while lent" }
        frees.incrementAndGet(index)
    }

    @Operation(nonParallelGroup = LANE)
    fun acquire(): String = lendAndKeep()

    /** The lane's last chunk, as [lendAndKeep] left it here. */
    protected var last: Any? = null

    // No answer, as below. Only for a chunk the lane let go of: while it holds it there is nothing to take again.
    @Operation(nonParallelGroup = LANE)
    fun readOn(
        @Param(name = "chunk") chunk: Int,
    ) {
        val it = last ?: return
        if (indexOf(it) != chunk || holders.get(chunk) != null) return
        if (holdsAgain(it)) holders.set(chunk, it)
    }

    protected abstract fun indexOf(chunk: Any): Int

    // No answer: whether a holder was there to release depends on when the lane stored it, which is the model's
    // bookkeeping, not the pool's behaviour.
    @Operation
    fun releaseChunk(
        @Param(name = "chunk") chunk: Int,
    ) {
        holders.getAndSet(chunk, null)?.let { releaseHolder(it) }
    }

    @Operation
    fun releaseKept(
        @Param(name = "chunk") chunk: Int,
    ) {
        slices.getAndSet(chunk, null)?.let { releaseSlice(it) }
    }

    @Operation
    fun close() {
        closed.set(true)
        closePool()
    }

    @Validate
    fun eachChunkFreedAtMostOnceAndAllOnceAtTheEnd() {
        for (i in 0 until CAPACITY) check(frees.get(i) <= 1) { "chunk $i freed ${frees.get(i)} times" }
        val everythingReleased = (0 until CAPACITY).all { holders.get(it) == null && slices.get(it) == null }
        if (closed.get() && everythingReleased) {
            for (i in 0 until created()) check(frees.get(i) == 1) { "chunk $i never freed" }
        }
    }

    companion object {
        const val CAPACITY = 2
    }
}

private const val LANE = "lane"

@OptIn(ExperimentalSansIoApi::class)
class ReceiveChunkPoolModel : PoolModel() {
    private val buffers = AtomicReferenceArray<PlatformBuffer?>(CAPACITY)
    private val memory =
        object : ChunkMemory {
            override fun allocate(size: Int): PlatformBuffer = BufferFactory.managed().allocate(size.bytes)

            override fun free(buffer: PlatformBuffer) {
                freed((0 until CAPACITY).first { buffers.get(it) === buffer })
            }
        }
    private val pool = ReceiveChunkPool(chunkSize = 4, capacity = CAPACITY, memory = memory)

    override fun lendAndKeep(): String =
        pool.acquire(
            lent = { chunk ->
                buffers.compareAndSet(chunk.index, null, chunk.buffer)
                slices.set(chunk.index, chunk.keep(0, 1))
                holders.set(chunk.index, chunk)
                last = chunk
                "lent ${chunk.index}"
            },
            exhausted = { "exhausted" },
            closed = { "closed" },
        )

    override fun holdsAgain(chunk: Any): Boolean = (chunk as ReceiveChunk).retainIfHeld()

    override fun indexOf(chunk: Any): Int = (chunk as ReceiveChunk).index

    override fun releaseHolder(holder: Any) = (holder as ReceiveChunk).release()

    override fun releaseSlice(slice: Any) = (slice as ByteSegments).close()

    override fun closePool() = pool.close()

    override fun created(): Int = (0 until CAPACITY).count { buffers.get(it) != null }
}

/** The control: close drains, then flags; a release checks the flag, then pushes. */
class NaiveCloseModel : PoolModel() {
    private class Chunk(
        val index: Int,
    ) {
        val count =
            java.util.concurrent.atomic
                .AtomicInteger()
    }

    private val stack = AtomicReference<List<Chunk>>(emptyList())
    private val isClosed = AtomicBoolean()
    private var made = 0

    override fun lendAndKeep(): String {
        if (isClosed.get()) return "closed"
        var popped: Chunk? = null
        while (popped == null) {
            val s = stack.get()
            if (s.isEmpty()) break
            if (stack.compareAndSet(s, s.drop(1))) popped = s.first()
        }
        val chunk = popped ?: if (made < CAPACITY) Chunk(made++) else return "exhausted"
        chunk.count.set(2)
        slices.set(chunk.index, chunk)
        holders.set(chunk.index, chunk)
        return "lent ${chunk.index}"
    }

    private fun drop(chunk: Chunk) {
        if (chunk.count.decrementAndGet() != 0) return
        if (isClosed.get()) {
            freed(chunk.index)
        } else {
            while (true) {
                val s = stack.get()
                if (stack.compareAndSet(s, listOf(chunk) + s)) return
            }
        }
    }

    override fun holdsAgain(chunk: Any): Boolean = false

    override fun indexOf(chunk: Any): Int = (chunk as Chunk).index

    override fun releaseHolder(holder: Any) = drop(holder as Chunk)

    override fun releaseSlice(slice: Any) = drop(slice as Chunk)

    override fun closePool() {
        while (true) {
            val s = stack.get()
            if (s.isEmpty()) break
            if (stack.compareAndSet(s, s.drop(1))) freed(s.first().index)
        }
        isClosed.set(true)
    }

    override fun created(): Int = made
}

private fun poolOptions(): ModelCheckingOptions =
    ModelCheckingOptions()
        .threads(3)
        .actorsPerThread(3)
        .actorsBefore(2)
        .actorsAfter(2)
        .iterations(50)
        .invocationsPerIteration(1000)
        .addCustomScenario {
            initial { actor(PoolModel::acquire) }
            parallel {
                thread {
                    actor(PoolModel::releaseKept, 0)
                    actor(PoolModel::acquire)
                }
                thread { actor(PoolModel::releaseChunk, 0) }
                thread { actor(PoolModel::close) }
            }
            post {
                actor(PoolModel::releaseChunk, 0)
                actor(PoolModel::releaseKept, 0)
                actor(PoolModel::releaseChunk, 1)
                actor(PoolModel::releaseKept, 1)
            }
        }

class ReceiveChunkPoolLincheckTest {
    @Test
    fun releaseAndCloseFreeEachChunkExactlyOnceAndNeverWhileLent() {
        poolOptions().check(ReceiveChunkPoolModel::class.java)
    }

    @Test
    fun theFlagAfterDrainCloseIsCaught() {
        val failure = assertFailsWith<LincheckAssertionError> { poolOptions().check(NaiveCloseModel::class.java) }
        assertContains(failure.message.orEmpty(), "never freed")
    }
}
