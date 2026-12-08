package com.ditchoom.socket

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.flow.ReadResult
import com.ditchoom.buffer.managed
import com.ditchoom.outcome.Failure
import com.ditchoom.socket.io.ChunkReads
import com.ditchoom.socket.io.LeaseTable
import org.jetbrains.lincheck.LincheckAssertionError
import org.jetbrains.lincheck.datastructures.ModelCheckingOptions
import org.jetbrains.lincheck.datastructures.Operation
import org.jetbrains.lincheck.datastructures.Validate
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertFailsWith
import kotlin.time.Duration

/**
 * [ScopedReads]' turn, model checked: two readers and a closer. [Validate]: no two blocks ever ran at once, no buffer went
 * back twice or under a block, and once closed with no block running every buffer is back.
 *
 * [TwoFlagsModel] is the control: "a block runs" and "closed" as two flags, so a close and a block's end can each see the
 * other and both give the buffer back. It MUST fail.
 */
abstract class TurnModel {
    private val blocks = AtomicInteger()
    protected val broken = ConcurrentHashMap.newKeySet<String>()
    protected val closed = AtomicBoolean()

    protected fun block() {
        if (blocks.incrementAndGet() != 1) broken += "two blocks at once"
        if (blocks.decrementAndGet() != 0) broken += "two blocks at once"
    }

    @Operation
    fun read() = readOne(keep = false)

    @Operation
    fun readKeeping() = readOne(keep = true)

    @Operation(nonParallelGroup = "closer")
    fun close() {
        closeLink()
        closed.set(true)
    }

    protected abstract fun readOne(keep: Boolean)

    protected abstract fun closeLink()

    protected abstract fun out(): List<Int>

    @Validate
    fun everyBufferIsBackOnce() {
        check(broken.isEmpty()) { "$broken" }
        val back = out()
        check(back.all { it <= 1 }) { "a buffer went back twice: $back" }
        if (closed.get()) check(back.all { it == 1 }) { "a buffer never went back: $back" }
    }
}

@OptIn(InternalSocketApi::class)
class ScopedReadsModel : TurnModel() {
    private class Chunk(
        val bytes: ReadBuffer,
    ) {
        val returns = AtomicInteger()
    }

    private class Chunks : ChunkReads {
        val given = ConcurrentLinkedQueue<Chunk>()

        override fun now(): Any =
            BufferFactory.managed().allocate(2).also {
                it.position(2)
                it.resetForRead()
                given += Chunk(it)
            }

        override suspend fun next(deadline: Duration): ReadResult = error("a chunk is always there")

        override fun giveBack(bytes: ReadBuffer) {
            given.single { it.bytes === bytes }.returns.incrementAndGet()
        }
    }

    private val chunks = Chunks()

    // Its own: the model checker rewinds each model between runs, and not the process's table.
    private val leases = LeaseTable(firstSlots = 4)
    private val reads = ScopedReads(chunks, leases)

    override fun readOne(keep: Boolean) {
        val taken =
            try {
                reads.takeNow(1)
            } catch (_: ReadInProgress) {
                return
            }
        if (taken is Failure) return
        block()
        if (!leases.isOpen(reads.lent.lease)) broken += "the block's bytes were taken back"
        if (keep) reads.readKept() else reads.readDone()
    }

    override fun closeLink() = reads.close()

    override fun out() = chunks.given.map { it.returns.get() }
}

/** The control. */
class TwoFlagsModel : TurnModel() {
    private val reading = AtomicBoolean()
    private val ended = AtomicBoolean()
    private val returns = ConcurrentHashMap<Int, AtomicInteger>()
    private val ids = AtomicInteger()

    @Volatile
    private var held = 0

    override fun readOne(keep: Boolean) {
        if (ended.get() || !reading.compareAndSet(false, true)) return
        if (held == 0) held = ids.incrementAndGet().also { returns[it] = AtomicInteger() }
        block()
        if (!keep) drop()
        reading.set(false)
        if (ended.get()) drop()
    }

    private fun drop() {
        val was = held
        if (was != 0) returns.getValue(was).incrementAndGet()
        held = 0
    }

    override fun closeLink() {
        ended.set(true)
        if (!reading.get()) drop()
    }

    override fun out() = returns.values.map { it.get() }
}

private fun turnOptions(): ModelCheckingOptions =
    ModelCheckingOptions()
        .iterations(0)
        .invocationsPerIteration(10_000)
        .addCustomScenario {
            parallel {
                thread {
                    actor(TurnModel::readKeeping)
                    actor(TurnModel::read)
                }
                thread { actor(TurnModel::readKeeping) }
                thread { actor(TurnModel::close) }
            }
        }.addCustomScenario {
            initial { actor(TurnModel::readKeeping) }
            parallel {
                thread { actor(TurnModel::readKeeping) }
                thread { actor(TurnModel::close) }
            }
        }

class ScopedReadsLincheckTest {
    @Test
    fun oneBlockAtATimeAndEveryBufferBackOnce() {
        turnOptions().check(ScopedReadsModel::class.java)
    }

    @Test
    fun twoFlagsGiveABufferBackTwiceOrNever() {
        assertFailsWith<LincheckAssertionError> { turnOptions().check(TwoFlagsModel::class.java) }
    }
}
