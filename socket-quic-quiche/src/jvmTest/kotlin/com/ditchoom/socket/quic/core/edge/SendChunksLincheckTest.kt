package com.ditchoom.socket.quic.core.edge

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.managed
import com.ditchoom.socket.quic.LincheckBudget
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
 * A chunk of the model, over a small heap buffer: its id is its address's high bits, so the loop can name the chunk it
 * reads, and a limit set on it after it went back counts as a touch after free.
 */
class Piece(
    val id: Long,
    position: Int,
    limit: Int,
    private val violations: AtomicInteger,
    private val inner: PlatformBuffer = BufferFactory.managed().allocate(limit),
) : PlatformBuffer by inner {
    val frees = AtomicInteger()

    init {
        inner.position(position)
    }

    override fun setLimit(limit: Int) {
        if (frees.get() != 0) violations.incrementAndGet()
        inner.setLimit(limit)
    }
}

/**
 * [SendChunks] as a stream's send queue uses it: one sender hands chunks over whole and copies
 * bytes into the queue's own chunk; the loop takes what waits and closes the queue. The audit, after everything ran and
 * the queue closed: every chunk queued went back exactly once, no refused chunk went back, and nobody touched a chunk
 * after it went back.
 */
abstract class SendChunksModel(
    private val closeIgnoringTheGate: Boolean,
) {
    private val ids = AtomicInteger()
    private val pieces = ConcurrentHashMap<Long, Piece>()
    private val queued = ConcurrentLinkedQueue<Piece>()
    private val refused = ConcurrentLinkedQueue<Piece>()
    private val violations = AtomicInteger()
    private val q = Pieces()

    /** The queue over model chunks; it starts with one slot, so the model grows it. */
    private class Pieces : SendChunks(firstSlots = 1) {
        override fun free(chunk: PlatformBuffer) {
            (chunk as Piece).frees.incrementAndGet()
        }

        override fun addressOf(chunk: PlatformBuffer): Long = (chunk as Piece).id shl SHIFT
    }

    @Operation(nonParallelGroup = "sender")
    fun handOver() {
        val piece = piece(position = 0, limit = 1)
        if (q.enter(SendChunks.SENDER) == GateEntry.Closed) return refused.plusAssign(piece)
        if (q.slotsFree() == 0) {
            refused += piece
        } else {
            queued += piece
            q.publish(piece, 1, ChunkKind.HandedOver)
        }
        q.leaveFreeing(SendChunks.SENDER)
    }

    @Operation(nonParallelGroup = "sender")
    fun copy() {
        if (q.enter(SendChunks.SENDER) == GateEntry.Closed) return
        if (q.openRoom() > 0) {
            val piece = q.openChunk() as Piece
            if (piece.frees.get() != 0) violations.incrementAndGet()
            piece.position(piece.position() + 1)
            q.extend(1)
        } else if (q.slotsFree() > 0) {
            val piece = piece(position = 1, limit = COPY_CAPACITY)
            queued += piece
            q.publish(piece, 1, ChunkKind.Copies)
        }
        q.leaveFreeing(SendChunks.SENDER)
    }

    @Operation(nonParallelGroup = "loop")
    fun drain() {
        if (q.enter(SendChunks.LOOP) == GateEntry.Closed) return
        val waiting = q.waiting()
        if (waiting > 0) {
            val piece = pieces.getValue(q.headAddress() shr SHIFT)
            if (piece.frees.get() != 0) violations.incrementAndGet()
            q.took(waiting)
        }
        q.leaveFreeing(SendChunks.LOOP)
    }

    @Operation(nonParallelGroup = "loop")
    fun shut() {
        if (closeIgnoringTheGate) {
            q.close()
            q.freeAll()
        } else if (q.close() == GateExit.FreeNow) {
            q.freeAll()
        }
    }

    /** After every thread has finished: the queue closes, then every chunk is accounted for. */
    @Validate
    fun validate() {
        if (q.close() == GateExit.FreeNow) q.freeAll()
        check(violations.get() == 0) { "a chunk was touched after it went back" }
        check(queued.all { it.frees.get() == 1 }) { "a queued chunk went back ${queued.map { it.frees.get() }} times" }
        check(refused.all { it.frees.get() == 0 }) { "a refused chunk went back" }
    }

    private fun piece(
        position: Int,
        limit: Int,
    ): Piece = Piece(ids.incrementAndGet().toLong(), position, limit, violations).also { pieces[it.id] = it }

    protected fun options(): ModelCheckingOptions =
        ModelCheckingOptions()
            .sequentialSpecification(SendChunksSpec::class.java)
            .threads(2)
            .actorsPerThread(3)
            .actorsBefore(1)
            .actorsAfter(0)
            .iterations(LincheckBudget.scaled(40))
            .invocationsPerIteration(LincheckBudget.scaled(3_000))

    private companion object {
        const val SHIFT = 16
        const val COPY_CAPACITY = 2
    }
}

class SendChunksLincheckTest : SendChunksModel(closeIgnoringTheGate = false) {
    @Test
    fun everyQueuedChunkGoesBackOnceAndNobodyTouchesItAfter() {
        options().check(this::class)
    }
}

/** The control: a close that frees while the sender or the loop is still inside. The model must catch it. */
class SendChunksClosingUnderASideLincheckTest : SendChunksModel(closeIgnoringTheGate = true) {
    @Test
    fun theModelCatchesAFreeUnderASideStillInside() {
        assertFailsWith<LincheckAssertionError> { options().check(this::class) }
    }
}

class SendChunksSpec {
    fun handOver() = Unit

    fun copy() = Unit

    fun drain() = Unit

    fun shut() = Unit
}
