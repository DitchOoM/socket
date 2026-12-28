package com.ditchoom.http.client

import org.jetbrains.lincheck.LincheckAssertionError
import org.jetbrains.lincheck.datastructures.ModelCheckingOptions
import org.jetbrains.lincheck.datastructures.Operation
import org.jetbrains.lincheck.datastructures.Validate
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertFailsWith

/**
 * One pooled exchange over the real [CallLife]: a call takes it, begins a run and ends, the run ends on another thread, and a second call
 * asks for it all along. Whatever the order: the exchange has one call at a time, it is given back once for each time it was taken, and
 * only when no run of that call is under way.
 *
 * [EndsWhateverRunsModel] is the control: a call that gives the exchange back as it ends, whatever runs. It must fail.
 */
internal abstract class CallLifeModel {
    protected val life = CallLife()
    private val calls = AtomicInteger()
    private val runs = AtomicInteger()
    private val wrong = AtomicInteger()
    private val takes = AtomicInteger()
    private val gives = AtomicInteger()

    protected abstract fun callEnds(): Boolean

    private fun giveBack() {
        gives.incrementAndGet()
        if (runs.get() != 0) wrong.incrementAndGet()
        calls.decrementAndGet()
        if (life.isOver) life.free()
    }

    private fun take(): Boolean {
        if (!life.claim()) return false
        takes.incrementAndGet()
        if (calls.incrementAndGet() != 1) wrong.incrementAndGet()
        return true
    }

    @Operation
    fun begins() = take().let { }

    /** The call's own thread or another: one run at a time. */
    @Operation
    fun runsOnce() {
        if (!life.beginRun()) return
        if (runs.incrementAndGet() != 1) wrong.incrementAndGet()
        runs.decrementAndGet()
        if (life.endRun()) giveBack()
    }

    @Operation(runOnce = true)
    fun ends() {
        if (callEnds()) giveBack()
    }

    @Validate
    fun oneCallAtATimeAndEachGivenBackOnce() {
        check(wrong.get() == 0) { "two calls had it, or it was given back under a run" }
        check(takes.get() == gives.get() + calls.get()) { "taken ${takes.get()}, given back ${gives.get()}, held ${calls.get()}" }
    }
}

internal class RealCallLifeModel : CallLifeModel() {
    override fun callEnds() = life.endCall()
}

internal class EndsWhateverRunsModel : CallLifeModel() {
    override fun callEnds(): Boolean {
        life.endCall()
        return true
    }
}

private fun options() =
    ModelCheckingOptions()
        .iterations(0)
        .invocationsPerIteration(4_000)
        .addCustomScenario {
            initial { actor(CallLifeModel::begins) }
            parallel {
                thread { actor(CallLifeModel::runsOnce) }
                thread { actor(CallLifeModel::ends) }
                thread { actor(CallLifeModel::begins) }
            }
        }

class CallLifeLincheckTest {
    @Test
    fun anExchangeHasOneCallAndGoesBackOnce() = options().check(RealCallLifeModel::class.java)
}

class EndsWhateverRunsLincheckTest {
    @Test
    fun anExchangeGivenBackUnderARunIsCaught() {
        assertFailsWith<LincheckAssertionError> { options().check(EndsWhateverRunsModel::class.java) }.let { }
    }
}
