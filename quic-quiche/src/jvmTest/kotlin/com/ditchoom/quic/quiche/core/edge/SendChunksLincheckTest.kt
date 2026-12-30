package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.BufferWrapper
import com.ditchoom.buffer.InternalBufferApi
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.managed
import com.ditchoom.quic.quiche.LincheckBudget
import com.ditchoom.quic.quiche.rewriteLargeClasses
import org.jetbrains.lincheck.LincheckAssertionError
import org.jetbrains.lincheck.LincheckSettings.MemoryModel
import org.jetbrains.lincheck.datastructures.ModelCheckingOptions
import org.jetbrains.lincheck.datastructures.Operation
import org.jetbrains.lincheck.datastructures.Validate
import org.jetbrains.lincheck.datastructures.forClasses
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertFailsWith

/**
 * A chunk of the model, over a small heap buffer: its id is its address's high bits, so the loop can name the chunk it
 * reads, and a limit set on it after it went back counts as a touch after free.
 */
@OptIn(InternalBufferApi::class)
class Piece(
    val id: Long,
    private val violations: AtomicInteger,
    private val inner: PlatformBuffer,
    val frees: AtomicInteger,
) : PlatformBuffer by inner,
    BufferWrapper {
    override fun wrapped(): PlatformBuffer = inner

    override fun setLimit(limit: Int) {
        if (frees.get() != 0) violations.incrementAndGet()
        inner.setLimit(limit)
    }
}

/**
 * The model checker for the send queue. Relaxed, the Java memory model's reorderings are explored, so a plain write the loop
 * reads as published is found. The audit that runs after the threads have finished reads the chunks' free counts without a
 * happens-before edge from a thread that freed them (Lincheck 4.0 shows it a stale count), so a model whose loop thread
 * frees chunks and ends with that audit runs sequentially consistent.
 */
internal fun sendChunksOptions(memory: MemoryModel = MemoryModel.RelaxedJava): ModelCheckingOptions {
    rewriteLargeClasses(memory)
    return ModelCheckingOptions()
        .memoryModel(memory)
        // The buffer library's fields are the model's chunk memory, not what is checked.
        .addGuarantee(forClasses { it.startsWith("com.ditchoom.buffer.") }.allMethods().ignore())
}

/** How a model's loop records the bytes it hands quiche. */
enum class LoopRecords { EveryByte, SkipsAnOwnChunkByte }

/** How large the model's copy chunks are: all the same, each new one smaller than the first, or cycling through sizes 2, 3 and 4. */
enum class CopySizes { Same, Shrinking, Varied }

/**
 * [SendChunks] as a stream's send queue uses it: one sender hands chunks of one or two bytes over whole, some starting
 * past the memory's first byte as an adopted run does, and copies one or two bytes at a time into the queue's own chunk,
 * whose size varies; the loop takes what waits and closes the queue. The audit, after everything ran,
 * the loop took what was left and the queue closed: every chunk queued went back exactly once, no refused chunk went
 * back, nobody touched a chunk after it went back, and the loop handed quiche exactly the bytes queued, in order, each
 * from its own chunk, all of them unless the queue was closed first.
 */
abstract class SendChunksModel(
    private val closeIgnoringTheGate: Boolean,
    private val records: LoopRecords = LoopRecords.EveryByte,
    private val sizes: CopySizes = CopySizes.Varied,
    protected val memory: MemoryModel = MemoryModel.RelaxedJava,
) {
    private val ids = AtomicInteger()
    private val violations = AtomicInteger()

    /**
     * Every chunk the model can queue, made before any thread runs: by capacity, [POOL] each, and handed out in order. The
     * memory model's replay cannot follow a buffer allocated while it checks.
     */
    private val pieces: Array<Piece> =
        Array(MAX_CAPACITY * POOL) { at ->
            Piece((at + 1).toLong(), violations, BufferFactory.managed().allocate((at / POOL + 1).bytes), AtomicInteger())
        }
    private val handedOut = Array(MAX_CAPACITY + 1) { AtomicInteger() }
    private val queued = ConcurrentLinkedQueue<Piece>()
    private val refused = ConcurrentLinkedQueue<Piece>()
    private val q = Pieces()

    /** Each byte as its chunk's id and its index in that chunk: as queued, and as the loop handed it to quiche. */
    private val expected = ConcurrentLinkedQueue<Long>()
    private val handed = ConcurrentLinkedQueue<Long>()
    private val shutDown = AtomicInteger()

    /** The queue over model chunks; it starts with one slot, so the model grows it. */
    private class Pieces : SendChunks() {
        override fun over(
            taken: Long,
            left: Long,
        ) = Unit

        override fun refused(left: Long) = Unit

        override fun free(chunk: ReadBuffer) {
            (chunk as Piece).frees.incrementAndGet()
        }

        override fun addressOf(chunk: ReadBuffer): Long = (chunk as Piece).id shl SHIFT
    }

    @Operation(nonParallelGroup = "sender")
    fun ownChunk() {
        val start = ids.get() % 2
        val length = 1 + ids.get() % 2
        val piece = piece(position = start, limit = start + length)
        if (q.enter(SendChunks.SENDER) == GateEntry.Closed) return refused.plusAssign(piece)
        if (q.slotsFree() == 0) {
            refused += piece
        } else {
            queued += piece
            for (at in start until start + length) expected += byteOf(piece.id, at)
            q.publishOwn(piece, length)
        }
        q.leaveFreeing(SendChunks.SENDER)
    }

    @Operation(nonParallelGroup = "sender")
    fun copy() {
        if (q.enter(SendChunks.SENDER) == GateEntry.Closed) return
        if (q.openRoom() > 0) {
            val piece = (q.open() as CopyChunk).memory as Piece
            if (piece.frees.get() != 0) violations.incrementAndGet()
            val joined = minOf(q.openRoom(), 1 + q.tailCount().toInt() % 2)
            for (at in piece.position() until piece.position() + joined) expected += byteOf(piece.id, at)
            piece.position(piece.position() + joined)
            q.extend(joined)
        } else if (q.slotsFree() > 0) {
            val piece = piece(position = 1, limit = copyCapacity())
            queued += piece
            expected += byteOf(piece.id, 0)
            q.publishCopy(piece, 1)
        }
        q.leaveFreeing(SendChunks.SENDER)
    }

    @Operation(nonParallelGroup = "loop")
    fun drain() {
        if (q.enter(SendChunks.LOOP) == GateEntry.Closed) return
        take()
        q.leaveFreeing(SendChunks.LOOP)
    }

    /** Inside the gate: hands quiche what the head chunk holds, byte by byte as the loop names them; false when nothing waits. */
    private fun take(): Boolean {
        val waiting = q.waiting()
        if (waiting == 0) return false
        val address = q.headAddress()
        val piece = pieces[(address shr SHIFT).toInt() - 1]
        if (piece.frees.get() != 0) violations.incrementAndGet()
        val from = (address and OFFSET).toInt()
        for (at in from until from + waiting) {
            if (at >= piece.capacity) violations.incrementAndGet()
            val skips = records == LoopRecords.SkipsAnOwnChunkByte && piece.capacity == 1
            if (!skips) handed += byteOf(piece.id, at)
        }
        q.took(waiting)
        return true
    }

    @Operation(nonParallelGroup = "loop")
    fun shut() {
        shutDown.incrementAndGet()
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
        if (q.enter(SendChunks.LOOP) == GateEntry.In) {
            while (take()) Unit
            q.leaveFreeing(SendChunks.LOOP)
        }
        if (q.close() == GateExit.FreeNow) q.freeAll()
        val sent = handed.toList()
        val all = expected.toList()
        check(sent == all.take(sent.size)) { "quiche was handed $sent, not the queued bytes $all in order" }
        check(shutDown.get() != 0 || sent.size == all.size) { "quiche was handed $sent of the queued $all" }
        check(violations.get() == 0) { "a chunk was touched after it went back, or read past its end" }
        check(queued.all { it.frees.get() == 1 }) { "a queued chunk went back ${queued.map { it.frees.get() }} times" }
        check(refused.all { it.frees.get() == 0 }) { "a refused chunk went back" }
    }

    private fun copyCapacity(): Int =
        when (sizes) {
            CopySizes.Same -> COPY_CAPACITY
            CopySizes.Shrinking -> if (queued.isEmpty()) COPY_CAPACITY else 1
            CopySizes.Varied -> 2 + queued.size % 3
        }

    private fun piece(
        position: Int,
        limit: Int,
    ): Piece {
        ids.incrementAndGet()
        val next = handedOut[limit].getAndIncrement()
        check(next < POOL) { "the model ran out of chunks of capacity $limit" }
        return pieces[(limit - 1) * POOL + next].also { it.position(position) }
    }

    protected fun options(): ModelCheckingOptions =
        sendChunksOptions(memory)
            .sequentialSpecification(SendChunksSpec::class.java)
            .threads(2)
            .actorsPerThread(3)
            .actorsBefore(1)
            .actorsAfter(0)
            .iterations(LincheckBudget.scaled(40))
            .invocationsPerIteration(LincheckBudget.scaled(3_000))

    private fun byteOf(
        id: Long,
        at: Int,
    ): Long = (id shl SHIFT) or at.toLong()

    private companion object {
        const val SHIFT = 16
        const val OFFSET = (1L shl SHIFT) - 1
        const val COPY_CAPACITY = 2
        const val MAX_CAPACITY = 4
        const val POOL = 10
    }
}

class SendChunksLincheckTest : SendChunksModel(closeIgnoringTheGate = false, memory = MemoryModel.SequentialConsistency) {
    @Test
    fun everyQueuedChunkGoesBackOnceAndNobodyTouchesItAfter() {
        options().check(this::class)
    }
}

/**
 * A value's own chunk queued while the loop looks, after the loop sent all before it: the loop may see its slot before the
 * queue's count includes its bytes. It is still sent whole, from its own memory, and goes back only after; the next
 * own chunk is sent from its own start and never past its end.
 */
class SendChunksOwnChunkLincheckTest : SendChunksModel(closeIgnoringTheGate = false) {
    @Test
    fun aValuesOwnChunkSeenBeforeItsBytesAreCountedIsSentWholeBeforeItGoesBack() {
        sendChunksOptions()
            .sequentialSpecification(SendChunksSpec::class.java)
            .addCustomScenario {
                initial {
                    actor(SendChunksOwnChunkLincheckTest::ownChunk)
                    actor(SendChunksOwnChunkLincheckTest::drain)
                }
                parallel {
                    thread { actor(SendChunksOwnChunkLincheckTest::ownChunk) }
                    thread { actor(SendChunksOwnChunkLincheckTest::drain) }
                }
                post {
                    actor(SendChunksOwnChunkLincheckTest::ownChunk)
                    actor(SendChunksOwnChunkLincheckTest::drain)
                }
            }.iterations(0)
            .invocationsPerIteration(LincheckBudget.scaled(3_000))
            .check(this::class)
    }
}

/**
 * Copies only: while the loop looks, after it sent all the open chunk held, the sender copies more into that chunk and
 * then seals it by queuing a new one. The sealed chunk is still sent whole before it goes back, and the new open chunk
 * is sent from its own start and never past its end.
 */
class SendChunksSealLincheckTest : SendChunksModel(closeIgnoringTheGate = false) {
    @Test
    fun aChunkSealedWhileTheLoopLooksIsSentWholeBeforeItGoesBack() {
        sendChunksOptions()
            .sequentialSpecification(SendChunksSpec::class.java)
            .addCustomScenario {
                initial {
                    actor(SendChunksSealLincheckTest::copy)
                    actor(SendChunksSealLincheckTest::drain)
                }
                parallel {
                    thread {
                        actor(SendChunksSealLincheckTest::copy)
                        actor(SendChunksSealLincheckTest::copy)
                    }
                    thread { actor(SendChunksSealLincheckTest::drain) }
                }
                post {
                    actor(SendChunksSealLincheckTest::copy)
                    actor(SendChunksSealLincheckTest::drain)
                }
            }.iterations(0)
            .invocationsPerIteration(LincheckBudget.scaled(3_000))
            .check(this::class)
    }
}

/**
 * While the loop looks at a full open chunk, the sender queues a smaller one after it. The loop bounds the bytes it
 * hands on by the chunk that holds them, not by the one the sender now copies into.
 */
class SendChunksSmallerNextLincheckTest : SendChunksModel(closeIgnoringTheGate = false, sizes = CopySizes.Shrinking) {
    @Test
    fun aChunkIsBoundedByItsOwnMemoryWhileASmallerOneIsQueued() {
        sendChunksOptions()
            .sequentialSpecification(SendChunksSpec::class.java)
            .addCustomScenario {
                initial {
                    actor(SendChunksSmallerNextLincheckTest::copy)
                    actor(SendChunksSmallerNextLincheckTest::copy)
                }
                parallel {
                    thread { actor(SendChunksSmallerNextLincheckTest::copy) }
                    thread { actor(SendChunksSmallerNextLincheckTest::drain) }
                }
                post { actor(SendChunksSmallerNextLincheckTest::drain) }
            }.iterations(0)
            .invocationsPerIteration(LincheckBudget.scaled(3_000))
            .check(this::class)
    }
}

/**
 * The slot array is full and the loop freed its first chunks: the next chunk takes a freed place, wrapping, while the loop
 * drains. Nothing the loop still reads is overwritten, and every chunk goes back once.
 */
class SendChunksWrapAroundLincheckTest : SendChunksModel(closeIgnoringTheGate = false) {
    @Test
    fun aChunkQueuedIntoAFreedPlaceWhileTheLoopDrainsOverwritesNothingItReads() {
        sendChunksOptions()
            .sequentialSpecification(SendChunksSpec::class.java)
            .addCustomScenario {
                initial {
                    repeat(4) { actor(SendChunksWrapAroundLincheckTest::copy) }
                    actor(SendChunksWrapAroundLincheckTest::drain)
                }
                parallel {
                    thread {
                        repeat(4) { actor(SendChunksWrapAroundLincheckTest::copy) }
                    }
                    thread {
                        actor(SendChunksWrapAroundLincheckTest::drain)
                        actor(SendChunksWrapAroundLincheckTest::drain)
                    }
                }
                post { actor(SendChunksWrapAroundLincheckTest::drain) }
            }.iterations(0)
            .invocationsPerIteration(LincheckBudget.scaled(3_000))
            .check(this::class)
    }
}

/**
 * The queue closes while the sender is inside, joining bytes to the open chunk or queuing the next one: the sender's leave
 * frees the chunks, the chunk it joined included, once, and nothing is joined after it went back.
 */
class SendChunksShutDuringAJoinLincheckTest : SendChunksModel(closeIgnoringTheGate = false, memory = MemoryModel.SequentialConsistency) {
    @Test
    fun aCloseWhileTheSenderJoinsFreesEveryChunkOnceAfterTheSenderLeaves() {
        sendChunksOptions(memory)
            .sequentialSpecification(SendChunksSpec::class.java)
            .addCustomScenario {
                initial { actor(SendChunksShutDuringAJoinLincheckTest::copy) }
                parallel {
                    thread {
                        actor(SendChunksShutDuringAJoinLincheckTest::copy)
                        actor(SendChunksShutDuringAJoinLincheckTest::copy)
                        actor(SendChunksShutDuringAJoinLincheckTest::copy)
                    }
                    thread {
                        actor(SendChunksShutDuringAJoinLincheckTest::drain)
                        actor(SendChunksShutDuringAJoinLincheckTest::shut)
                        actor(SendChunksShutDuringAJoinLincheckTest::drain)
                    }
                }
            }.iterations(0)
            .invocationsPerIteration(LincheckBudget.scaled(3_000))
            .check(this::class)
    }
}

/** The stream's owner closes the queue as the loop does, with the sender at work: every chunk still goes back once. */
class SendChunksShutFromBothSidesLincheckTest : SendChunksModel(closeIgnoringTheGate = false, memory = MemoryModel.SequentialConsistency) {
    @Operation(nonParallelGroup = "owner")
    fun shutByOwner() = shut()

    @Test
    fun aCloseByTheOwnerAndOneByTheLoopFreeEveryChunkOnce() {
        sendChunksOptions(memory)
            .sequentialSpecification(SendChunksSpec::class.java)
            .addCustomScenario {
                initial { actor(SendChunksShutFromBothSidesLincheckTest::copy) }
                parallel {
                    thread {
                        actor(SendChunksShutFromBothSidesLincheckTest::copy)
                        actor(SendChunksShutFromBothSidesLincheckTest::copy)
                    }
                    thread {
                        actor(SendChunksShutFromBothSidesLincheckTest::drain)
                        actor(SendChunksShutFromBothSidesLincheckTest::shut)
                    }
                    thread { actor(SendChunksShutFromBothSidesLincheckTest::shutByOwner) }
                }
            }.iterations(0)
            .invocationsPerIteration(LincheckBudget.scaled(3_000))
            .check(this::class)
    }
}

/** The control: a loop that loses a byte of an own chunk. The byte-order audit must catch it. */
class SendChunksLosingAByteLincheckTest :
    SendChunksModel(closeIgnoringTheGate = false, records = LoopRecords.SkipsAnOwnChunkByte, memory = MemoryModel.SequentialConsistency) {
    @Test
    fun theModelCatchesAnOwnChunkByteNeverSent() {
        val found = assertFailsWith<LincheckAssertionError> { options().check(this::class) }
        assertContains(found.message.orEmpty(), "quiche was handed")
    }
}

/** The control: a close that frees while the sender or the loop is still inside. The model must catch it. */
class SendChunksClosingUnderASideLincheckTest :
    SendChunksModel(closeIgnoringTheGate = true, memory = MemoryModel.SequentialConsistency) {
    @Test
    fun theModelCatchesAFreeUnderASideStillInside() {
        val found = assertFailsWith<LincheckAssertionError> { options().check(this::class) }
        assertContains(found.message.orEmpty(), "went back")
    }
}

class SendChunksSpec {
    fun ownChunk() = Unit

    fun copy() = Unit

    fun drain() = Unit

    fun shut() = Unit

    fun shutByOwner() = Unit
}
