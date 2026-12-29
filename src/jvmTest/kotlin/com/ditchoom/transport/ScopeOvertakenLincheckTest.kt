@file:OptIn(
    com.ditchoom.sansio.EngineApi::class,
    com.ditchoom.sansio.ExperimentalSansIoApi::class,
    com.ditchoom.transport.InternalSocketApi::class,
    ExperimentalAtomicApi::class,
)

package com.ditchoom.transport

import com.ditchoom.sansio.Nanos
import com.ditchoom.sansio.ScopeEnd
import org.jetbrains.lincheck.LincheckAssertionError
import org.jetbrains.lincheck.datastructures.ModelCheckingOptions
import org.jetbrains.lincheck.datastructures.Operation
import org.jetbrains.lincheck.datastructures.Validate
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertFailsWith
import kotlin.time.Duration.Companion.seconds

/**
 * Two ends overtake a graceful one at once, one at once and one with a nearer limit, over the scope's own step ([overtaken]). In every order the end
 * goes on as the nearer says. The scope itself is more than Lincheck 4.0 can run.
 *
 * [LooksThenStoresModel] is the control: it looks which is nearer and stores a step later. It must fail.
 */
abstract class ScopeOvertakenModel {
    protected val state = AtomicReference<ScopeState>(ScopeState.Ending(FIRST, ScopeEnd.ShutdownCalled, RUN))

    protected abstract fun overtakes(how: Shutdown)

    @Operation(runOnce = true)
    fun oneEndsItAtOnce() = overtakes(Shutdown.Immediate)

    @Operation(runOnce = true)
    fun anotherHasANearerLimit() = overtakes(Shutdown.Graceful(5.seconds))

    @Validate
    fun theNearestStays() {
        val how = (state.load() as ScopeState.Ending).how
        check(how == Shutdown.Immediate) { "an end at once was moved back to $how" }
    }

    private companion object {
        val FIRST = Shutdown.Graceful(10.seconds)
        val RUN = ConnectionScope.Run(ConnectionScope.EndMode.AfterThrow, null, Nanos(0))
    }
}

class RealScopeOvertakenModel : ScopeOvertakenModel() {
    override fun overtakes(how: Shutdown) = state.overtaken(how) { }
}

class LooksThenStoresModel : ScopeOvertakenModel() {
    override fun overtakes(how: Shutdown) {
        val now = state.load() as ScopeState.Ending
        if (how.nearerThan(now.how)) state.store(ScopeState.Ending(how, now.by, now.run))
    }
}

private fun options() =
    ModelCheckingOptions()
        .iterations(0)
        .invocationsPerIteration(3_000)
        .addCustomScenario {
            parallel {
                thread { actor(ScopeOvertakenModel::oneEndsItAtOnce) }
                thread { actor(ScopeOvertakenModel::anotherHasANearerLimit) }
            }
        }

class ScopeOvertakenLincheckTest {
    @Test
    fun ofTwoThatOvertakeAtOnceTheNearerStays() = options().check(RealScopeOvertakenModel::class.java)
}

class LooksThenStoresLincheckTest {
    @Test
    fun anEndThatIsMovedBackIsCaught() {
        val found = assertFailsWith<LincheckAssertionError> { options().check(LooksThenStoresModel::class.java) }
        assertContains(found.stackTraceToString(), "an end at once was moved back to")
    }
}
