package com.ditchoom.http.h3.client

import kotlinx.coroutines.DisposableHandle
import org.jetbrains.lincheck.LincheckAssertionError
import org.jetbrains.lincheck.datastructures.ModelCheckingOptions
import org.jetbrains.lincheck.datastructures.Operation
import org.jetbrains.lincheck.datastructures.Validate
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertFailsWith

/**
 * A wait's first two armings hand their handles in, in any order, while the request they are for ends, over the real [Rearmed]. In every
 * order nothing waits on for a request that is over, and a request still running is waited for by its newest arming.
 *
 * [LastOneInModel] is the control: whichever handle comes last stays. It must fail.
 */
abstract class RearmedModel {
    private class Handle : DisposableHandle {
        val disposed = AtomicInteger(0)

        override fun dispose() = disposed.incrementAndGet().let { }
    }

    private val first = Handle()
    private val second = Handle()
    private val over = AtomicInteger(0)

    protected abstract fun armed(
        turn: Int,
        handle: DisposableHandle,
    )

    protected abstract fun dispose()

    @Operation(runOnce = true)
    fun theFirstHandsIn() = armed(1, first)

    @Operation(runOnce = true)
    fun theSecondHandsIn() = armed(2, second)

    @Operation(runOnce = true)
    fun theRequestIsOver() {
        dispose()
        over.set(1)
    }

    @Validate
    fun theNewestAloneWaits() {
        check(over.get() == 0 || second.disposed.get() > 0) { "a request that is over is still waited for" }
        check(over.get() == 1 || second.disposed.get() == 0) { "a request that runs is waited for by nobody" }
    }
}

class RealRearmedModel : RearmedModel() {
    private class Wait : Rearmed() {
        fun hands(
            turn: Int,
            handle: DisposableHandle,
        ) = if (turn == 1) armedFirst(handle) else armedAgain(turn, handle)
    }

    private val wait = Wait()

    override fun armed(
        turn: Int,
        handle: DisposableHandle,
    ) = wait.hands(turn, handle)

    override fun dispose() = wait.dispose()
}

class LastOneInModel : RearmedModel() {
    private object Over : DisposableHandle {
        override fun dispose() = Unit
    }

    private val held = AtomicReference<DisposableHandle>()

    override fun armed(
        turn: Int,
        handle: DisposableHandle,
    ) {
        if (held.getAndSet(handle) === Over) {
            handle.dispose()
            held.set(Over)
        }
    }

    override fun dispose() = held.getAndSet(Over)?.dispose() ?: Unit
}

private fun options() =
    ModelCheckingOptions()
        .iterations(0)
        .invocationsPerIteration(3_000)
        .addCustomScenario {
            parallel {
                thread { actor(RearmedModel::theFirstHandsIn) }
                thread { actor(RearmedModel::theSecondHandsIn) }
                thread { actor(RearmedModel::theRequestIsOver) }
            }
        }

class RearmedLincheckTest {
    @Test
    fun aRequestThatIsOverIsWaitedForNoMore() = options().check(RealRearmedModel::class.java)
}

class LastOneInLincheckTest {
    @Test
    fun anOlderHandleThatStaysIsCaught() {
        val found = assertFailsWith<LincheckAssertionError> { options().check(LastOneInModel::class.java) }
        assertContains(found.stackTraceToString(), "a request that is over is still waited for")
    }
}
