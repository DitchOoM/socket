@file:OptIn(InternalBufferApi::class, com.ditchoom.sansio.ExperimentalSansIoApi::class)

package com.ditchoom.io.chunk

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.InternalBufferApi
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.managed
import com.ditchoom.buffer.pool.ByteSegments
import com.ditchoom.buffer.pool.isolateSegmentTable
import org.jetbrains.lincheck.datastructures.IntGen
import org.jetbrains.lincheck.datastructures.ModelCheckingOptions
import org.jetbrains.lincheck.datastructures.Operation
import org.jetbrains.lincheck.datastructures.Param
import org.jetbrains.lincheck.datastructures.Validate
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicIntegerArray
import java.util.concurrent.atomic.AtomicReferenceArray
import kotlin.test.Test

/**
 * Pieces that a reader keeps past its read, against the lane that lends on, other readers that let go, and the close of the connection at that
 * moment, model checked over the real [ReceiveChunkPool]: the memory of a chunk goes back once, when nobody holds it any more and never before,
 * and each is counted once, as the link's or its reader's.
 */
@Param(name = "chunk", gen = IntGen::class, conf = "0:2")
class KeptPastCloseModel {
    init {
        isolateSegmentTable()
    }

    private class Piece(
        val chunk: ReceiveChunk,
        val bytes: ByteSegments,
    )

    private val buffers = AtomicReferenceArray<PlatformBuffer?>(SLOTS)
    private val frees = AtomicIntegerArray(SLOTS)

    /** How many hold the chunk, as they see it: one less just before they let go. */
    private val holders = AtomicIntegerArray(SLOTS)

    /** Which of those are a reader's own. */
    private val readers = AtomicIntegerArray(SLOTS)
    private val unread = AtomicReferenceArray<Piece?>(SLOTS)
    private val kept = AtomicReferenceArray<Piece?>(SLOTS)
    private val closed = AtomicBoolean()
    private val memory =
        object : ChunkMemory {
            override fun allocate(size: Int): PlatformBuffer = BufferFactory.managed().allocate(size.bytes)

            override fun free(buffer: PlatformBuffer) {
                val index = (0 until SLOTS).first { buffers.get(it) === buffer }
                check(holders.get(index) == 0) { "chunk $index went back while it is held" }
                frees.incrementAndGet(index)
            }
        }
    private val pool = ReceiveChunkPool(chunkSize = 4, capacity = CAPACITY, memory = memory)

    @Operation(nonParallelGroup = "lane")
    fun lane() =
        pool.acquire(
            lent = { chunk ->
                buffers.set(chunk.index, chunk.buffer)
                holders.set(chunk.index, 1)
                readers.set(chunk.index, 0)
                val piece = Piece(chunk, chunk.keep(0, 1))
                chunk.release()
                unread.set(chunk.index, piece)
            },
            exhausted = { },
            closed = { },
        )

    @Operation
    fun keeps(
        @Param(name = "chunk") chunk: Int,
    ) {
        val piece = unread.getAndSet(chunk, null) ?: return
        if (!pool.takeOver(piece.chunk)) return letsGo(piece)
        readers.set(chunk, 1)
        kept.set(chunk, piece)
    }

    @Operation
    fun reads(
        @Param(name = "chunk") chunk: Int,
    ) {
        letsGo(unread.getAndSet(chunk, null) ?: return)
    }

    @Operation
    fun closesKept(
        @Param(name = "chunk") chunk: Int,
    ) {
        letsGo(kept.getAndSet(chunk, null) ?: return)
    }

    @Operation
    fun close() {
        closed.set(true)
        pool.close()
    }

    private fun letsGo(piece: Piece) {
        holders.decrementAndGet(piece.chunk.index)
        piece.bytes.close()
    }

    @Validate
    fun eachWentBackOnceAndNoneIsCountedThatNobodyHolds() {
        val held = (0 until SLOTS).count { holders.get(it) > 0 }
        check(pool.lentNow == held) { "${pool.lentNow} are counted, $held are held" }
        val links = (0 until SLOTS).count { holders.get(it) > 0 && readers.get(it) == 0 }
        if (!closed.get()) check(pool.canLend() == (links < CAPACITY)) { "the link holds $links of its own" }
        for (i in 0 until SLOTS) {
            val expected = if (closed.get() && buffers.get(i) != null && holders.get(i) == 0) 1 else 0
            check(frees.get(i) == expected) { "chunk $i went back ${frees.get(i)} times, not $expected" }
        }
    }

    companion object {
        const val CAPACITY = 2
        const val SLOTS = 3
    }
}

class KeptPastCloseLincheckTest {
    @Test
    fun aKeptChunkGoesBackOnceWhoeverLetsGoLast() {
        ModelCheckingOptions()
            .threads(3)
            .actorsPerThread(3)
            .actorsBefore(2)
            .actorsAfter(1)
            .iterations(50)
            .invocationsPerIteration(1000)
            .addCustomScenario {
                initial {
                    actor(KeptPastCloseModel::lane)
                    actor(KeptPastCloseModel::lane)
                }
                parallel {
                    thread {
                        actor(KeptPastCloseModel::lane)
                        actor(KeptPastCloseModel::lane)
                    }
                    thread {
                        actor(KeptPastCloseModel::keeps, 0)
                        actor(KeptPastCloseModel::closesKept, 0)
                    }
                    thread {
                        actor(KeptPastCloseModel::keeps, 1)
                        actor(KeptPastCloseModel::close)
                    }
                }
            }.check(KeptPastCloseModel::class.java)
    }
}
