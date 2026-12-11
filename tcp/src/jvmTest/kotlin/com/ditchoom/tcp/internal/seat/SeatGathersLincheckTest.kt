@file:OptIn(InternalSocketLoopApi::class)

package com.ditchoom.tcp.internal.seat

import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.managed
import com.ditchoom.transport.io.Entry
import com.ditchoom.transport.io.GatherStart
import com.ditchoom.transport.io.PackingWriter
import com.ditchoom.transport.io.PendingWrite
import com.ditchoom.transport.loop.InternalSocketLoopApi
import org.jetbrains.lincheck.LincheckAssertionError
import org.jetbrains.lincheck.datastructures.IntGen
import org.jetbrains.lincheck.datastructures.ModelCheckingOptions
import org.jetbrains.lincheck.datastructures.Operation
import org.jetbrains.lincheck.datastructures.Param
import org.jetbrains.lincheck.datastructures.Validate
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicIntegerArray
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertFailsWith

/**
 * [SeatGathers] model checked: callers write on their own threads while the loop takes turns. The socket takes all on
 * one call and one byte on the next (so gathers both finish and park on a full send buffer), and a caller writes only
 * one gather before handing off, so inline writes, the drain, the park and the hand-off all race. [Validate] checks
 * the promise once the loop has run everything owed: every write left exactly once, its bytes together and in order,
 * the socket was never written by two threads at once, and the loop never had the same task queued twice.
 *
 * [DroppedHandOff] is the control: a loop side that loses a hand-off. It MUST fail; if it passes, this check no longer
 * reaches the hand-off.
 *
 * [SeatGathersContendedModel] writes as suspending callers do: on a contended link (its last gather carried several
 * writes) the caller that finds it free owns the queue but starts the gather only after its turn, while the others
 * queue and the loop runs. Its control, [DroppedDeferredStart], loses that start and MUST fail: if it passes, no
 * deferred start was reached.
 */
@Param(name = "id", gen = IntGen::class, conf = "0:3")
abstract class SeatGathersModel {
    private val done = AtomicIntegerArray(IDS)
    private val submitted = AtomicIntegerArray(IDS)
    private val stream = ConcurrentLinkedQueue<Byte>()
    private val inWrite = AtomicInteger()
    private val overlaps = AtomicInteger()
    private val jobs = ConcurrentLinkedQueue<Runnable>()
    private val queued = AtomicInteger()
    private val doubleQueued = AtomicInteger()
    private val onLoop = ThreadLocal.withInitial { false }

    private val calls = AtomicInteger()

    /** Takes everything on even calls and one byte on odd ones, so gathers both finish and park. */
    private val socket =
        Writev { sources, count ->
            if (inWrite.incrementAndGet() != 1) overlaps.incrementAndGet()
            var left = if (calls.getAndIncrement() % 2 == 0) Long.MAX_VALUE else 1L
            var taken = 0L
            for (i in 0 until count) {
                val b = sources[i]!!.nioBytes()
                while (b.hasRemaining() && left > 0) {
                    stream.add(b.get())
                    left--
                    taken++
                }
            }
            inWrite.decrementAndGet()
            taken
        }

    protected abstract fun handOffLost(): Boolean

    /** Gathers a caller writes before handing off: 1 makes the budget hand-off race everything. */
    protected open fun callerBudget(): Int = 1

    /** How a write enters: at once ([GatherStart.Now]), or as a suspending caller may (deferred on a contended link). */
    internal open fun latestStart(): GatherStart = GatherStart.Now

    /** The control's fault: an owner that deferred its gather never starts it. */
    protected open fun deferredStartLost(): Boolean = false

    private val gathers: SeatGathers =
        SeatGathers(
            socket,
            object : WriteInterest {
                override val onLoop: Boolean get() = this@SeatGathersModel.onLoop.get()

                override fun armWrite() = owe()

                override fun handOff() {
                    if (!handOffLost()) owe()
                }

                override fun closeLink() = error("nobody cancels here")
            },
            callerGathers = callerBudget(),
            coalescing = WriteCoalescing.Turn,
        )

    private fun owe() {
        if (queued.incrementAndGet() != 1) doubleQueued.incrementAndGet()
        jobs.add(Runnable { gathers.resume() })
    }

    private val writer = PackingWriter(gathers) { _, _ -> error("no suspended callers") }.also { gathers.writer = it }

    private inner class Write(
        val id: Int,
    ) : PendingWrite() {
        override val buffer =
            BufferFactory.managed().allocate(2.bytes).also {
                it.writeByte(id.toByte())
                it.writeByte(id.toByte())
                it.resetForRead()
            }

        override fun written() {
            done.incrementAndGet(id)
        }

        override fun failed(cause: Throwable) = throw cause
    }

    @Operation
    fun write(
        @Param(name = "id") id: Int,
    ) {
        val w = Write(id)
        w.arm()
        submitted.incrementAndGet(id)
        // A deferred owner's turn is whatever the other threads do between these two steps.
        if (writer.enter(w, latestStart()) == Entry.Deferred && !deferredStartLost()) writer.startDeferred()
    }

    @Operation(nonParallelGroup = LOOP)
    fun loopTurn() {
        val job = jobs.poll() ?: return
        queued.decrementAndGet()
        onLoop.set(true)
        try {
            job.run()
        } finally {
            onLoop.set(false)
        }
    }

    @Operation(nonParallelGroup = LOOP)
    fun finish() {
        repeat(IDS * 4) { loopTurn() }
        finished = true
    }

    @Volatile
    private var finished = false

    @Validate
    fun everyWriteLeftOnceWhole() {
        check(overlaps.get() == 0) { "the socket was written by two threads at once" }
        check(doubleQueued.get() == 0) { "a seat task was queued while already queued" }
        if (!finished) return
        val bytes = stream.toList()
        for (id in 0 until IDS) {
            val asked = submitted.get(id)
            val copies = bytes.count { it.toInt() == id }
            check(done.get(id) == asked && copies == 2 * asked) {
                "write $id: submitted $asked, written() ${done.get(id)} times, $copies bytes on the wire (stranded or doubled): $bytes"
            }
        }
        var i = 0
        while (i < bytes.size) {
            check(bytes[i] == bytes[i + 1]) { "a write's bytes were split or reordered: $bytes" }
            i += 2
        }
    }

    companion object {
        const val IDS = 4
    }
}

private const val LOOP = "loop"

class SeatGathersHonestModel : SeatGathersModel() {
    override fun handOffLost() = false
}

class DroppedHandOff : SeatGathersModel() {
    override fun handOffLost() = true
}

class SeatGathersContendedModel : SeatGathersModel() {
    override fun handOffLost() = false

    override fun latestStart() = GatherStart.AfterCallersTurn
}

class DroppedDeferredStart : SeatGathersModel() {
    override fun handOffLost() = false

    override fun latestStart() = GatherStart.AfterCallersTurn

    override fun deferredStartLost() = true
}

/** Two writes queue behind a third in flight (a gather of two), then the first writer writes again on a contended free link. */
private fun contendedOptions(): ModelCheckingOptions =
    ModelCheckingOptions()
        .iterations(0)
        .invocationsPerIteration(5000)
        .addCustomScenario {
            parallel {
                thread {
                    actor(SeatGathersModel::write, 0)
                    actor(SeatGathersModel::write, 3)
                }
                thread { actor(SeatGathersModel::write, 1) }
                thread { actor(SeatGathersModel::write, 2) }
                thread {
                    actor(SeatGathersModel::loopTurn)
                    actor(SeatGathersModel::loopTurn)
                }
            }
            post { actor(SeatGathersModel::finish) }
        }

private fun gatherOptions(): ModelCheckingOptions =
    ModelCheckingOptions()
        .iterations(0)
        .invocationsPerIteration(5000)
        .addCustomScenario {
            initial { actor(SeatGathersModel::write, 0) }
            parallel {
                thread {
                    actor(SeatGathersModel::loopTurn)
                    actor(SeatGathersModel::loopTurn)
                }
                thread { actor(SeatGathersModel::write, 1) }
                thread { actor(SeatGathersModel::write, 2) }
            }
            post { actor(SeatGathersModel::finish) }
        }.addCustomScenario {
            parallel {
                thread {
                    actor(SeatGathersModel::write, 0)
                    actor(SeatGathersModel::write, 3)
                }
                thread { actor(SeatGathersModel::write, 1) }
                thread {
                    actor(SeatGathersModel::loopTurn)
                    actor(SeatGathersModel::loopTurn)
                    actor(SeatGathersModel::loopTurn)
                }
            }
            post { actor(SeatGathersModel::finish) }
        }

class SeatGathersLincheckTest {
    @Test
    fun inlineWritesTheDrainAndTheHandOffLoseAndDoubleNothing() {
        gatherOptions().check(SeatGathersHonestModel::class.java)
    }

    @Test
    fun aLostHandOffStrandsAWrite() {
        val failure = assertFailsWith<LincheckAssertionError> { gatherOptions().check(DroppedHandOff::class.java) }
        assertContains(failure.message.orEmpty(), "stranded")
    }

    @Test
    fun aDeferredStartRacesWritersHandOffsAndTheLoopAndLosesAndDoublesNothing() {
        contendedOptions().check(SeatGathersContendedModel::class.java)
    }

    @Test
    fun aLostDeferredStartStrandsAWrite() {
        val failure = assertFailsWith<LincheckAssertionError> { contendedOptions().check(DroppedDeferredStart::class.java) }
        assertContains(failure.message.orEmpty(), "stranded")
    }
}
