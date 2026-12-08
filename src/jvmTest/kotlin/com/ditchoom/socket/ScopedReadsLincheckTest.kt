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
 * back twice or under a block, once closed with no block running every buffer is back, and the blocks saw every byte once,
 * in order, whether they read all of a chunk or left half of it.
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
    fun read() = readOne(Use.All)

    @Operation
    fun readSome() = readOne(Use.Some)

    @Operation(nonParallelGroup = "closer")
    fun close() {
        closeLink()
        closed.set(true)
    }

    /** How much of what it is lent a block reads. */
    protected enum class Use { All, Some }

    protected abstract fun readOne(use: Use)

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

        private val sent = AtomicInteger()

        override fun now(): Any =
            BufferFactory.managed().allocate(2).also {
                val number = sent.getAndIncrement() * 2
                it.writeByte(number.toByte())
                it.writeByte((number + 1).toByte())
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
    private val seen = AtomicInteger()

    override fun readOne(use: Use) {
        val taken =
            try {
                reads.takeNow(1)
            } catch (_: ReadInProgress) {
                return
            }
        if (taken is Failure) return
        block()
        if (!leases.isOpen(reads.lent.lease)) broken += "the block's bytes were taken back"
        val bytes = leases.bytes(reads.lent.lease)
        do {
            if (bytes.readByte().toInt() != seen.getAndIncrement()) broken += "a byte lost, repeated or out of order"
        } while (use == Use.All && bytes.hasRemaining())
        reads.readDone()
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

    override fun readOne(use: Use) {
        if (ended.get() || !reading.compareAndSet(false, true)) return
        if (held == 0) held = ids.incrementAndGet().also { returns[it] = AtomicInteger() }
        block()
        if (use == Use.All) drop()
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
                    actor(TurnModel::readSome)
                    actor(TurnModel::read)
                }
                thread { actor(TurnModel::readSome) }
                thread { actor(TurnModel::close) }
            }
        }.addCustomScenario {
            initial { actor(TurnModel::readSome) }
            parallel {
                thread { actor(TurnModel::readSome) }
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
