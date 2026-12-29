package com.ditchoom.sansio

import org.jetbrains.lincheck.LincheckAssertionError
import org.jetbrains.lincheck.datastructures.ModelCheckingOptions
import org.jetbrains.lincheck.datastructures.Operation
import org.jetbrains.lincheck.datastructures.Validate
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertFailsWith

/**
 * A session lies down between two dials while a transport says that the network is another one and an app or a monitor that it is worth a try,
 * over the real [Redial]. In every order the session is awake afterwards (it was woken, or told at once that it need not sleep), and what it
 * hears is the stronger word.
 *
 * [LooksBeforeItLiesDownModel] is the control: a wait that looks for the ring before it says who is to be woken. It must fail.
 */
abstract class RedialModel {
    private val awake = AtomicBoolean()

    /** The session lies down, to be woken by [wake]; false when it need not. */
    protected abstract fun lieDown(wake: () -> Unit): Boolean

    protected abstract fun anotherNetwork()

    protected abstract fun worthATry()

    protected abstract fun hearsOfAnotherNetwork(): Boolean

    @Operation(runOnce = true)
    fun theSessionLiesDown() {
        if (!lieDown { awake.set(true) }) awake.set(true)
    }

    @Operation(runOnce = true)
    fun theNetworkIsAnother() = anotherNetwork()

    @Operation(runOnce = true)
    fun theNetworkIsWorthATry() = worthATry()

    @Validate
    fun theSessionIsAwakeAndHearsTheStrongerWord() {
        check(awake.get()) { "the session sleeps on, and somebody rang" }
        check(hearsOfAnotherNetwork()) { "the word of another network is gone" }
    }
}

class RealRedialModel : RedialModel() {
    private val redial = Redial().also { it.rest() }

    override fun lieDown(wake: () -> Unit): Boolean = redial.arm { wake() }

    override fun anotherNetwork() = redial.anotherNetwork()

    override fun worthATry() = redial.dialNow()

    override fun hearsOfAnotherNetwork(): Boolean = redial.listen() === Redial.Heard.AnotherNetwork
}

class LooksBeforeItLiesDownModel : RedialModel() {
    private val rang = AtomicBoolean()
    private val sleeper = AtomicReference<() -> Unit> {}

    override fun lieDown(wake: () -> Unit): Boolean {
        val still = !rang.get()
        sleeper.set(wake)
        return still
    }

    private fun ring() {
        rang.set(true)
        sleeper.get()()
    }

    override fun anotherNetwork() = ring()

    override fun worthATry() = ring()

    override fun hearsOfAnotherNetwork(): Boolean = true
}

private fun options() =
    ModelCheckingOptions()
        .iterations(0)
        .invocationsPerIteration(3_000)
        .addCustomScenario {
            parallel {
                thread { actor(RedialModel::theSessionLiesDown) }
                thread { actor(RedialModel::theNetworkIsAnother) }
                thread { actor(RedialModel::theNetworkIsWorthATry) }
            }
        }

class RedialLincheckTest {
    @Test
    fun aSessionThatWasRungIsAwake() = options().check(RealRedialModel::class.java)
}

class LooksBeforeItLiesDownLincheckTest {
    @Test
    fun aRingBetweenTheLookAndTheWaitIsCaught() {
        val found = assertFailsWith<LincheckAssertionError> { options().check(LooksBeforeItLiesDownModel::class.java) }
        assertContains(found.stackTraceToString(), "the session sleeps on")
    }
}
