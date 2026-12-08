package com.ditchoom.socket.internal.sansio

import org.jetbrains.lincheck.LincheckAssertionError
import org.jetbrains.lincheck.datastructures.IntGen
import org.jetbrains.lincheck.datastructures.ModelCheckingOptions
import org.jetbrains.lincheck.datastructures.Operation
import org.jetbrains.lincheck.datastructures.Param
import org.jetbrains.lincheck.datastructures.Validate
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertFailsWith

/**
 * The pump's [LaneSignal], model checked: posters on any thread, one lane that takes or parks. [Validate] checks the two
 * promises the pump's liveness rests on, after the lane's last take:
 * - a lane parked at the end was given every bit posted (none posted after it parked: that post would have roused it);
 * - every park that a post came after was roused exactly once.
 *
 * [FlagBesideBitsModel] is the control: the bits and a parked flag in two words, so a post that sets its bit after the
 * lane looked and reads the flag before the lane set it leaves the lane parked with the bit pending. It MUST fail.
 */
@Param(name = "bit", gen = IntGen::class, conf = "0:3")
abstract class SignalModel {
    protected val posted = AtomicInteger()
    protected val taken = AtomicInteger()
    protected val parks = AtomicInteger()
    protected val rouses = AtomicInteger()
    private val ended = AtomicBoolean()

    protected abstract fun postBit(bit: Int)

    /** The lane takes, or parks; answers the bits taken. */
    protected abstract fun takeOrParkOnce(): Int

    protected abstract fun takeOnce(): Int

    protected abstract val parkedNow: Boolean

    @Operation
    fun post(
        @Param(name = "bit") bit: Int,
    ) {
        posted.getAndUpdate { it or (1 shl bit) }
        postBit(1 shl bit)
    }

    @Operation(nonParallelGroup = LANE)
    fun lane() {
        if (parkedNow) return
        taken.getAndUpdate { it or takeOrParkOnce() }
    }

    /** The lane's last turn: if it is not parked, it takes what is left. */
    @Operation(nonParallelGroup = LANE)
    fun last() {
        if (!parkedNow) taken.getAndUpdate { it or takeOnce() }
        ended.set(true)
    }

    @Validate
    fun noBitIsLeftBehindAParkedLane() {
        if (!ended.get()) return
        if (parkedNow) check(taken.get() == posted.get()) { "parked with bits ${posted.get() and taken.get().inv()} pending" }
        val open = if (parkedNow) 1 else 0
        check(rouses.get() == parks.get() - open) { "${parks.get()} parks, ${rouses.get()} rouses, parked now: $open" }
    }

    companion object {
        const val LANE = "lane"
    }
}

class LaneSignalModel : SignalModel() {
    private val signal = LaneSignal()
    private val rouse = Rouse { rouses.incrementAndGet() }

    override fun postBit(bit: Int) = signal.post(bit)

    override fun takeOrParkOnce(): Int {
        val bits = signal.takeOrPark(rouse)
        if (bits == 0) parks.incrementAndGet()
        return bits
    }

    override fun takeOnce(): Int = signal.take()

    override val parkedNow: Boolean get() = signal.isParked
}

/** The control: bits in one word, the parked flag in another. */
class FlagBesideBitsModel : SignalModel() {
    private val bits = AtomicInteger()
    private val parked = AtomicBoolean()

    override fun postBit(bit: Int) {
        bits.getAndUpdate { it or bit }
        if (parked.compareAndSet(true, false)) rouses.incrementAndGet()
    }

    override fun takeOrParkOnce(): Int {
        val b = bits.getAndSet(0)
        if (b != 0) return b
        parked.set(true)
        parks.incrementAndGet()
        return 0
    }

    override fun takeOnce(): Int = bits.getAndSet(0)

    override val parkedNow: Boolean get() = parked.get()
}

private fun signalOptions(): ModelCheckingOptions =
    ModelCheckingOptions()
        .iterations(0)
        .invocationsPerIteration(5000)
        .addCustomScenario {
            parallel {
                thread {
                    actor(SignalModel::lane)
                    actor(SignalModel::lane)
                }
                thread { actor(SignalModel::post, 0) }
                thread { actor(SignalModel::post, 1) }
            }
            post { actor(SignalModel::last) }
        }.addCustomScenario {
            initial { actor(SignalModel::post, 2) }
            parallel {
                thread {
                    actor(SignalModel::lane)
                    actor(SignalModel::lane)
                    actor(SignalModel::lane)
                }
                thread {
                    actor(SignalModel::post, 0)
                    actor(SignalModel::post, 1)
                }
                thread { actor(SignalModel::post, 3) }
            }
            post { actor(SignalModel::last) }
        }

class LaneSignalLincheckTest {
    @Test
    fun aParkedLaneIsNeverLeftWithBitsPendingAndIsRousedOncePerPark() {
        signalOptions().check(LaneSignalModel::class.java)
    }

    @Test
    fun theFlagBesideTheBitsLosesAWakeUp() {
        val failure = assertFailsWith<LincheckAssertionError> { signalOptions().check(FlagBesideBitsModel::class.java) }
        assertContains(failure.message.orEmpty(), "pending")
    }
}
