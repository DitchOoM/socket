package com.ditchoom.socket.testkit.flight

import org.jetbrains.lincheck.LincheckAssertionError
import org.jetbrains.lincheck.datastructures.ModelCheckingOptions
import org.jetbrains.lincheck.datastructures.Operation
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.test.Test
import kotlin.test.assertFailsWith

/**
 * [RingTrail]'s freeze, model checked: **linearizable against a sequential ring**, where an event after the freeze is
 * not counted and the count never moves once frozen. Two coroutines record, each from one thread at a time (its
 * `nonParallelGroup`), as a coroutine's one thread does; any thread freezes and reads the count.
 *
 * [CheckThenClaimLincheckTest] is the control: the freeze as it was, a look at a flag and then a claim on the count. It
 * MUST fail; if it passes, this test has stopped exploring the race it exists for.
 */
abstract class FreezeModel {
    protected abstract fun record(coroutine: Int)

    protected abstract fun freezeNow()

    protected abstract fun countNow(): Long

    @Operation(nonParallelGroup = FIRST)
    fun recordFirst() = record(0)

    @Operation(nonParallelGroup = SECOND)
    fun recordSecond() = record(1)

    @Operation
    fun freeze() = freezeNow()

    @Operation
    fun recorded(): Long = countNow()

    private companion object {
        const val FIRST = "first"
        const val SECOND = "second"
    }
}

class RingTrailFreezeModel : FreezeModel() {
    private val trail = RingTrail(4)
    private val coroutines = List(2) { TrailElement(trail, trail.nextId()) }

    // Its thread leaving it, which records a suspension.
    override fun record(coroutine: Int) = coroutines[coroutine].restoreThreadContext(EmptyCoroutineContext, Unit)

    override fun freezeNow() = trail.freeze()

    override fun countNow() = trail.recorded()
}

/** The control: look whether frozen, then claim, in two steps. */
class CheckThenClaimModel : FreezeModel() {
    private val frozen = AtomicBoolean(false)
    private val count = AtomicLong()

    override fun record(coroutine: Int) {
        if (frozen.get()) return
        count.incrementAndGet()
    }

    override fun freezeNow() = frozen.set(true)

    override fun countNow() = count.get()
}

private fun freezeOptions(): ModelCheckingOptions =
    ModelCheckingOptions()
        .addCustomScenario {
            parallel {
                thread { actor(FreezeModel::recordFirst) }
                thread {
                    actor(FreezeModel::freeze)
                    actor(FreezeModel::recorded)
                    actor(FreezeModel::recorded)
                }
            }
        }.threads(3)
        .actorsPerThread(3)
        .actorsBefore(1)
        .actorsAfter(1)
        .iterations(20)
        .invocationsPerIteration(500)

class RingTrailFreezeLincheckTest {
    @Test
    fun aFreezeAndAnEventsClaimHappenInOneOrder() {
        freezeOptions().check(RingTrailFreezeModel::class.java)
    }
}

class CheckThenClaimLincheckTest {
    @Test
    fun theCheckThenClaimFreezeIsCaught() {
        assertFailsWith<LincheckAssertionError> { freezeOptions().check(CheckThenClaimModel::class.java) }
    }
}
