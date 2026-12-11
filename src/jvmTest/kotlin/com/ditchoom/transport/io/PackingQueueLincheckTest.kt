package com.ditchoom.transport.io

import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.managed
import org.jetbrains.lincheck.LincheckAssertionError
import org.jetbrains.lincheck.datastructures.IntGen
import org.jetbrains.lincheck.datastructures.ModelCheckingOptions
import org.jetbrains.lincheck.datastructures.Operation
import org.jetbrains.lincheck.datastructures.Param
import org.jetbrains.lincheck.datastructures.Validate
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicIntegerArray
import java.util.concurrent.atomic.AtomicReference
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertFailsWith

/**
 * [PackingQueue], model checked against itself run sequentially: writers on any thread offer, and the owner (whoever
 * an offer made it, one at a time, so one lane) drains what is queued when its gather completes. [Validate] checks the
 * packing promise: once the owner has drained until idle, every write was started or drained exactly once; a write
 * left queued with nobody owning the queue (a lost wake-up) fails it.
 *
 * [FlagThenStackModel] is the control: a busy flag beside a plain stack, so a write that saw "busy" pushes after the
 * owner found the stack empty and went idle. It MUST fail; if it passes, this check has stopped exploring that race.
 */
@Param(name = "id", gen = IntGen::class, conf = "0:3")
abstract class QueueModel {
    protected val outcomes = AtomicIntegerArray(IDS) // 0 none, 1 started, 2 queued, 3 refused
    protected val handled = AtomicIntegerArray(IDS) // times started or drained
    protected val owners = AtomicInteger()

    protected abstract fun offerId(id: Int): String

    /** Drains once: the ids taken, oldest first, "idle", or "closed". */
    protected abstract fun drainOnce(): String

    @Operation
    fun write(
        @Param(name = "id") id: Int,
    ): String = offerId(id)

    // No answers from the owner's side: whether a completion found an owner depends on when the model counted it,
    // which is bookkeeping, not the queue's behaviour. What the owner drained is checked by [Validate].
    @Operation(nonParallelGroup = OWNER)
    fun complete() {
        if (owners.get() != 0) drainOnce()
    }

    /** The owner's last completions: drain until idle. */
    @Operation(nonParallelGroup = OWNER)
    fun finish() {
        repeat(IDS + 2) { if (owners.get() != 0) drainOnce() }
        finished.set(true)
    }

    private val finished = AtomicBoolean()

    @Validate
    fun everyWriteIsTakenExactlyOnceUnlessRefused() {
        if (!finished.get()) return
        check(owners.get() == 0) { "still busy after draining" }
        for (id in 0 until IDS) {
            when (outcomes.get(id)) {
                0, 3 -> check(handled.get(id) == 0) { "write $id handled but never offered" }
                else -> check(handled.get(id) == 1) { "write $id handled ${handled.get(id)} times (lost wake-up if 0)" }
            }
        }
    }

    companion object {
        const val IDS = 4
    }
}

private const val OWNER = "owner"

class PackingQueueModel : QueueModel() {
    private val queue = PackingQueue()

    private class Write : PendingWrite() {
        override val buffer = BufferFactory.managed().allocate(1.bytes)

        override fun written() {}

        override fun failed(cause: Throwable) {}
    }

    private val writes = Array(IDS) { Write() }

    override fun offerId(id: Int): String =
        when (val o = queue.offer(writes[id])) {
            Offered.Start -> {
                outcomes.set(id, 1)
                handled.incrementAndGet(id)
                owners.incrementAndGet()
                "start"
            }
            Offered.Queued -> {
                outcomes.set(id, 2)
                "queued"
            }
            is Offered.Refused -> {
                outcomes.set(id, 3)
                "refused"
            }
        }

    override fun drainOnce(): String =
        when (val d = queue.drain()) {
            IdleTop -> {
                owners.decrementAndGet()
                "idle"
            }
            is PendingWrite -> {
                val taken = StringBuilder()
                var w: PendingWrite? = d
                while (w != null) {
                    val id = writes.indexOfFirst { it === w }
                    handled.incrementAndGet(id)
                    taken.append(id)
                    w = w.nextInBatch
                }
                taken.toString()
            }
            else -> "closed"
        }
}

/** The control: a busy flag and a separate stack. */
class FlagThenStackModel : QueueModel() {
    private val busy = AtomicBoolean()
    private val stack = AtomicReference<List<Int>>(emptyList())

    override fun offerId(id: Int): String {
        if (busy.compareAndSet(false, true)) {
            outcomes.set(id, 1)
            handled.incrementAndGet(id)
            owners.incrementAndGet()
            return "start"
        }
        outcomes.set(id, 2)
        while (true) {
            val s = stack.get()
            if (stack.compareAndSet(s, s + id)) return "queued"
        }
    }

    override fun drainOnce(): String {
        val taken = stack.getAndSet(emptyList())
        if (taken.isEmpty()) {
            busy.set(false)
            owners.decrementAndGet()
            return "idle"
        }
        taken.forEach { handled.incrementAndGet(it) }
        return taken.joinToString("")
    }
}

// Only the scenarios below: a random one could offer the same write twice at once, which no caller can do.
private fun queueOptions(): ModelCheckingOptions =
    ModelCheckingOptions()
        .iterations(0)
        .invocationsPerIteration(5000)
        .addCustomScenario {
            initial { actor(QueueModel::write, 0) }
            parallel {
                thread {
                    actor(QueueModel::complete)
                    actor(QueueModel::complete)
                }
                thread { actor(QueueModel::write, 1) }
                thread { actor(QueueModel::write, 2) }
            }
            post { actor(QueueModel::finish) }
        }.addCustomScenario {
            initial {
                actor(QueueModel::write, 0)
                actor(QueueModel::write, 1)
            }
            parallel {
                thread {
                    actor(QueueModel::complete)
                    actor(QueueModel::complete)
                    actor(QueueModel::write, 3)
                }
                thread { actor(QueueModel::write, 2) }
            }
            post { actor(QueueModel::finish) }
        }

class PackingQueueLincheckTest {
    @Test
    fun noQueuedWriteIsLeftWithoutAnOwner() {
        queueOptions().check(PackingQueueModel::class.java)
    }

    @Test
    fun theFlagBesideAStackLosesAWakeUp() {
        val failure = assertFailsWith<LincheckAssertionError> { queueOptions().check(FlagThenStackModel::class.java) }
        assertContains(failure.message.orEmpty(), "handled 0 times")
    }
}
