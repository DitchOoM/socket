package com.ditchoom.sansio

import org.jetbrains.lincheck.LincheckAssertionError
import org.jetbrains.lincheck.datastructures.IntGen
import org.jetbrains.lincheck.datastructures.ModelCheckingOptions
import org.jetbrains.lincheck.datastructures.Operation
import org.jetbrains.lincheck.datastructures.Param
import org.jetbrains.lincheck.datastructures.Validate
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlin.test.Test
import kotlin.test.assertFailsWith

/**
 * [ObserverLane], model checked. Producers offer from any thread; the drain runs only when a start was asked for
 * ([LaneModel.drainIfStarted], as the runtime's job does). [Validate], at every quiescent point: every event offered is
 * delivered, counted dropped, or waits behind a start (none stranded), and none is delivered twice. Order is
 * [ObserverLaneTests]'.
 *
 * [WakeBeforePublishModel] is the control: an offer that asks for a drain before its event is queued, and a drain that
 * does not look again once it lets go, so an event queued just after a drain's last look is stranded. It MUST fail; if
 * it passes, this check has stopped exploring the offer-versus-drain race.
 */
@Param(name = "n", gen = IntGen::class, conf = "1:3")
abstract class LaneModel {
    protected val started = AtomicBoolean()
    protected val delivered = ConcurrentLinkedQueue<Int>()
    protected val dropped = AtomicLong()
    private val offered = AtomicLong()

    protected abstract fun offer(event: Fact)

    protected abstract fun drain()

    protected fun seen(event: Observed) {
        when (event) {
            is Dropped -> dropped.addAndGet(event.count)
            is Tagged -> delivered.add(event.tag)
            else -> error("unexpected $event")
        }
    }

    @Operation
    fun offerOne(
        @Param(name = "n") n: Int,
    ) {
        offered.incrementAndGet()
        offer(Tagged(n * 100 + Thread.currentThread().id.toInt() % 100, n))
    }

    @Operation(nonParallelGroup = DRAIN)
    fun drainIfStarted() {
        if (started.getAndSet(false)) drain()
    }

    @Validate
    fun noneStrandedNoneTwice() {
        val waiting = offered.get() - delivered.size - dropped.get()
        check(waiting >= 0) { "delivered ${delivered.size} + dropped ${dropped.get()} of ${offered.get()} offered" }
        check(waiting == 0L || started.get()) { "$waiting events offered and no drain asked for" }
    }

    class Tagged(
        val tag: Int,
        val n: Int,
    ) : Fact() {
        override val level: Level get() = Level.Info
        override val at: Where get() = Where.Delivery

        override fun write(out: FactWriter): Unit = out.put("n", n)
    }

    companion object {
        const val DRAIN = "drain"
    }
}

class ObserverLaneModel : LaneModel() {
    private val lane = ObserverLane(Observer { seen(it) }, DrainStart { started.set(true) }, capacity = 2)

    override fun offer(event: Fact) = lane.offer(event)

    override fun drain() = lane.drain()
}

/** The control: a start asked for before the event is queued, and a drain that never looks again after it lets go. */
class WakeBeforePublishModel : LaneModel() {
    private val queue = ConcurrentLinkedQueue<Fact>()
    private val draining = AtomicBoolean()

    override fun offer(event: Fact) {
        if (draining.compareAndSet(false, true)) started.set(true)
        queue.add(event)
    }

    override fun drain() {
        while (true) seen(queue.poll() ?: break)
        draining.set(false)
    }
}

private fun laneOptions(): ModelCheckingOptions =
    ModelCheckingOptions()
        .threads(3)
        .actorsPerThread(2)
        .actorsBefore(1)
        .actorsAfter(1)
        .iterations(50)
        .invocationsPerIteration(1000)
        .addCustomScenario {
            parallel {
                thread {
                    actor(LaneModel::drainIfStarted)
                    actor(LaneModel::drainIfStarted)
                }
                thread {
                    actor(LaneModel::offerOne, 1)
                    actor(LaneModel::offerOne, 2)
                }
                thread { actor(LaneModel::offerOne, 3) }
            }
        }

class ObserverLaneLincheckTest {
    @Test
    fun offersAndDrainsStrandNothing() {
        laneOptions().check(ObserverLaneModel::class.java)
    }
}

class WakeBeforePublishLincheckTest {
    @Test
    fun anEventQueuedAfterTheDrainsLastLookIsCaught() {
        assertFailsWith<LincheckAssertionError> { laneOptions().check(WakeBeforePublishModel::class.java) }
    }
}
