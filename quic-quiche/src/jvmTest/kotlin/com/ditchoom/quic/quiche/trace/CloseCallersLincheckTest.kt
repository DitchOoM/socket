package com.ditchoom.quic.quiche.trace

import com.ditchoom.quic.quiche.caughtSaying
import com.ditchoom.quic.quiche.shortModel
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Runnable
import org.jetbrains.lincheck.datastructures.Operation
import org.jetbrains.lincheck.datastructures.Validate
import java.util.concurrent.atomic.AtomicInteger
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.test.Test

/**
 * A caller without a dispatcher waits for a close on a place of its own ([CloserPlace.Given]); the connection ends while the caller gives up,
 * and another asks for a place. In every order the caller goes on once at most, and as many places are free afterwards as there were.
 *
 * [GivesBackBothWaysModel] is the control: a place that both the end and the leaving caller give back. It must fail.
 */
abstract class CloseCallersModel {
    protected val wentOn = AtomicInteger()

    protected abstract fun end()

    protected abstract fun leave()

    /** Another caller has a place and leaves it. */
    protected abstract fun another()

    protected abstract fun free(): Int

    @Operation(runOnce = true)
    fun theConnectionEnds() = end()

    @Operation(runOnce = true)
    fun theCallerLeaves() = leave()

    @Operation(runOnce = true)
    fun anotherComesAndGoes() = another()

    @Validate
    fun everyPlaceIsFreeOnce() {
        check(wentOn.get() <= 1) { "the caller went on ${wentOn.get()} times" }
        val free = free()
        check(free == MOST) { "$free of $MOST places are free" }
    }

    protected companion object {
        const val MOST = 2
    }
}

class RealCloseCallersModel : CloseCallersModel() {
    private object Here : CoroutineDispatcher() {
        override fun dispatch(
            context: CoroutineContext,
            block: Runnable,
        ) = block.run()
    }

    private val callers = CloseCallers(MOST, Here)
    private val place = callers.placeOf(EmptyCoroutineContext) as CloserPlace.Given

    override fun end() = place.goesOn { wentOn.incrementAndGet() }

    override fun leave() = place.leave()

    override fun another() {
        val got = callers.placeOf(EmptyCoroutineContext)
        if (got is CloserPlace.Given) got.leave()
    }

    override fun free(): Int {
        var free = 0
        while (callers.placeOf(EmptyCoroutineContext) is CloserPlace.Given) free++
        return free
    }
}

class GivesBackBothWaysModel : CloseCallersModel() {
    private val places = AtomicInteger(MOST - 1)
    private val left = AtomicInteger()

    override fun end() {
        if (left.get() != 0) return
        wentOn.incrementAndGet()
        places.incrementAndGet()
    }

    override fun leave() {
        left.set(1)
        if (wentOn.get() == 0) places.incrementAndGet()
    }

    override fun another() = Unit

    override fun free(): Int = places.get()
}

private fun options() =
    shortModel().addCustomScenario {
        parallel {
            thread { actor(CloseCallersModel::theConnectionEnds) }
            thread { actor(CloseCallersModel::theCallerLeaves) }
            thread { actor(CloseCallersModel::anotherComesAndGoes) }
        }
    }

class CloseCallersLincheckTest {
    @Test
    fun aPlaceIsGivenBackOnceHoweverItsCallerGoes() = options().check(RealCloseCallersModel::class.java)
}

class GivesBackBothWaysLincheckTest {
    @Test
    fun aPlaceGivenBackTwiceIsCaught() = caughtSaying("places are free") { options().check(GivesBackBothWaysModel::class.java) }
}
