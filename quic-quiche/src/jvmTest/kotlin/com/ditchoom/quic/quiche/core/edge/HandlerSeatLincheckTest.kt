package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.quic.quiche.LincheckBudget
import com.ditchoom.quic.quiche.core.sched.HandlerHome
import com.ditchoom.quic.quiche.core.sched.HandlerLane
import com.ditchoom.quic.quiche.core.sched.HandlerPool
import com.ditchoom.quic.quiche.core.sched.HandlerThreads
import com.ditchoom.quic.quiche.core.sched.LoopHandlers
import com.ditchoom.quic.quiche.core.sched.PoolLife
import com.ditchoom.quic.quiche.core.sched.testContained
import com.ditchoom.quic.quiche.core.testing.StillClock
import com.ditchoom.quic.session.QuicSessionId
import kotlinx.coroutines.Runnable
import org.jetbrains.lincheck.LincheckAssertionError
import org.jetbrains.lincheck.datastructures.ModelCheckingOptions
import org.jetbrains.lincheck.datastructures.Operation
import org.jetbrains.lincheck.datastructures.Validate
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertFailsWith
import kotlin.time.Duration.Companion.seconds

/**
 * Two callers want the streams of one connection while a third asks for its lane, over the real [HandlerSeat] and its pool. In every order one of
 * two that want the same streams gets them, everybody has the connection's one lane, and the pool counts one use for each that was let in: one
 * more would keep its threads for good, one less would end them under a handler.
 *
 * [CountsWhoLostModel] is the control: the pool is entered before the seat is asked, and never left. It must fail.
 */
abstract class HandlerSeatModel {
    private val claimed = AtomicInteger()

    /** Whether the streams are the caller's now. */
    protected abstract fun claims(): Boolean

    protected abstract fun enters()

    /** The uses the pool counts, less those of [enters]. */
    protected abstract fun counted(): Int

    /** How many lanes were given out. */
    protected abstract fun lanes(): Int

    @Operation
    fun aCallerWantsTheStreams() {
        if (claims()) claimed.incrementAndGet()
    }

    @Operation(runOnce = true)
    fun aBlockWantsTheLane() = enters()

    @Validate
    fun oneHasThemOnOneLane() {
        check(claimed.get() == 1) { "${claimed.get()} callers have the streams" }
        check(counted() == 1) { "1 caller has the streams, and the pool counts ${counted()}" }
        check(lanes() == 1) { "one connection has ${lanes()} lanes" }
    }
}

class RealHandlerSeatModel : HandlerSeatModel() {
    private val pool =
        HandlerPool(HandlerThreads.Driven(1), "lincheck", ::testContained, clock = StillClock, offPool = { }, watchSteps = { })
    private val loop = LoopHandlers(Runnable { }, "loop", 1.seconds, clock = StillClock)
    private val seat = HandlerSeat(HandlerHome.Workers(pool), loop, QuicSessionId("seat"))
    private val lane = AtomicReference<HandlerLane?>()
    private val others = AtomicInteger()
    private val entered = AtomicInteger()

    private fun got(one: HandlerLane) {
        if (!lane.compareAndSet(null, one) && lane.get() !== one) others.incrementAndGet()
    }

    override fun claims(): Boolean =
        when (val claim = seat.claim(Handled.Both)) {
            is HandlerClaim.Claimed -> {
                got(claim.lane)
                true
            }
            HandlerClaim.Taken -> false
            HandlerClaim.Refused -> error("the pool runs")
        }

    override fun enters() {
        when (val entry = seat.enter()) {
            is LaneEntry.Entered -> got(entry.lane)
            LaneEntry.Refused -> error("the pool runs")
        }
        entered.incrementAndGet()
    }

    override fun counted(): Int {
        repeat(entered.getAndSet(0)) { seat.left() }
        return (pool.life() as PoolLife.Running).uses.count
    }

    override fun lanes(): Int = 1 + others.get()
}

class CountsWhoLostModel : HandlerSeatModel() {
    private val uses = AtomicInteger()
    private val handled = AtomicInteger()

    override fun claims(): Boolean {
        if (handled.get() == 1) return false
        uses.incrementAndGet()
        return handled.compareAndSet(0, 1)
    }

    override fun enters() = Unit

    override fun counted(): Int = uses.get()

    override fun lanes(): Int = 1
}

private fun options() =
    ModelCheckingOptions()
        .iterations(0)
        .invocationsPerIteration(LincheckBudget.scaled(3_000))
        .addCustomScenario {
            parallel {
                thread { actor(HandlerSeatModel::aCallerWantsTheStreams) }
                thread { actor(HandlerSeatModel::aCallerWantsTheStreams) }
                thread { actor(HandlerSeatModel::aBlockWantsTheLane) }
            }
        }

class HandlerSeatLincheckTest {
    @Test
    fun oneCallerHasTheStreamsAndThePoolCountsItOnce() = options().check(RealHandlerSeatModel::class.java)
}

class CountsWhoLostLincheckTest {
    @Test
    fun aClaimThatLostAndStaysCountedIsCaught() {
        val found = assertFailsWith<LincheckAssertionError> { options().check(CountsWhoLostModel::class.java) }
        assertContains(found.stackTraceToString(), "the pool counts 2")
    }
}
