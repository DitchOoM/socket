package com.ditchoom.sansio

import com.ditchoom.buffer.bytes
import org.jetbrains.lincheck.LincheckAssertionError
import org.jetbrains.lincheck.datastructures.IntGen
import org.jetbrains.lincheck.datastructures.ModelCheckingOptions
import org.jetbrains.lincheck.datastructures.Operation
import org.jetbrains.lincheck.datastructures.Param
import org.jetbrains.lincheck.datastructures.Validate
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlin.test.Test
import kotlin.test.assertFailsWith

/**
 * [Credit], model checked. Holders release from any thread; the lane takes only when woken ([CreditModel.takeIfWoken],
 * as a host's flush does). [Validate], at every quiescent point: every octet released is taken or waits behind a wake
 * (none stranded), and none is taken twice or made up.
 *
 * [WakeBeforeAddModel] is the control: a release that decides on the wake from a read made before its add, so a lane
 * that takes in between finds nothing and the add is stranded. It MUST fail; if it passes, this check has stopped
 * exploring the release-versus-take race.
 */
@Param(name = "bytes", gen = IntGen::class, conf = "1:3")
abstract class CreditModel {
    protected val woken = AtomicBoolean()
    protected val wake = LaneWake { woken.set(true) }
    private val releasedTotal = AtomicLong()
    private val takenTotal = AtomicLong()

    protected abstract fun release(bytes: Int)

    protected abstract fun take(): Long

    // No answers: what one take returns depends on wake timing a correct cell is free to have; the totals are the check.
    @Operation
    fun released(
        @Param(name = "bytes") bytes: Int,
    ) {
        releasedTotal.addAndGet(bytes.toLong())
        release(bytes)
    }

    @Operation(nonParallelGroup = LANE)
    fun takeIfWoken() {
        if (woken.getAndSet(false)) takenTotal.addAndGet(take())
    }

    @Validate
    fun nothingStrandedNothingMadeUp() {
        val waiting = releasedTotal.get() - takenTotal.get()
        check(waiting >= 0) { "took ${takenTotal.get()} of ${releasedTotal.get()} released" }
        check(waiting == 0L || woken.get()) { "$waiting octets released and no wake to take them" }
    }
}

class CreditCellModel : CreditModel() {
    private val credit = Credit()

    override fun release(bytes: Int) = credit.released(bytes.bytes, wake)

    override fun take(): Long = credit.take().inWholeBytes
}

/** The control: the wake is decided before the add, from a sum the lane may take in between. */
class WakeBeforeAddModel : CreditModel() {
    private val sum = AtomicLong()

    override fun release(bytes: Int) {
        val wasEmpty = sum.get() == 0L
        if (wasEmpty) wake.wake()
        sum.addAndGet(bytes.toLong())
    }

    override fun take(): Long = sum.getAndSet(0L)
}

private fun creditOptions(): ModelCheckingOptions =
    ModelCheckingOptions()
        .threads(3)
        .actorsPerThread(3)
        .actorsBefore(1)
        .actorsAfter(2)
        .iterations(50)
        .invocationsPerIteration(1000)
        .addCustomScenario {
            parallel {
                thread {
                    actor(CreditModel::takeIfWoken)
                    actor(CreditModel::takeIfWoken)
                }
                thread {
                    actor(CreditModel::released, 1)
                    actor(CreditModel::released, 2)
                }
                thread { actor(CreditModel::released, 3) }
            }
            post { actor(CreditModel::takeIfWoken) }
        }

class CreditLincheckTest {
    @Test
    fun releasesAndTakesHaveOneOrderAndNoCreditIsStranded() {
        creditOptions().check(CreditCellModel::class.java)
    }
}

class WakeBeforeAddLincheckTest {
    @Test
    fun theWakeDecidedBeforeTheAddIsCaught() {
        assertFailsWith<LincheckAssertionError> { creditOptions().check(WakeBeforeAddModel::class.java) }
    }
}
