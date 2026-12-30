package com.ditchoom.io

import kotlinx.coroutines.CancellableContinuation
import kotlinx.coroutines.suspendCancellableCoroutine
import org.jetbrains.lincheck.LincheckAssertionError
import org.jetbrains.lincheck.datastructures.ModelCheckingOptions
import org.jetbrains.lincheck.datastructures.Operation
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.coroutines.Continuation
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.coroutines.resume
import kotlin.coroutines.startCoroutine
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertFailsWith

/** A coroutine that waits as [waits] does until [open], or finds it open and does not wait. */
abstract class WaitUntilOpenModel {
    protected val gate = AtomicReference<Any>(Unit)
    protected val open = AtomicInteger()

    protected abstract fun waits(): suspend () -> Unit

    protected suspend fun opened() =
        suspendCancellableCoroutine<Unit> { waiter ->
            gate.set(waiter)
            if (open.get() != 0) resumeWaiter()
        }

    @Suppress("UNCHECKED_CAST")
    private fun resumeWaiter() {
        val waiter = gate.getAndSet(Unit)
        if (waiter is CancellableContinuation<*>) (waiter as CancellableContinuation<Unit>).resume(Unit)
    }

    @Operation(runOnce = true)
    fun goesToWait() {
        waits().startCoroutine(
            object : Continuation<Unit> {
                override val context: CoroutineContext get() = EmptyCoroutineContext

                override fun resumeWith(result: Result<Unit>) = Unit
            },
        )
    }

    @Operation(runOnce = true)
    fun open() {
        open.set(1)
        resumeWaiter()
    }
}

class WaitInAFunctionModel : WaitUntilOpenModel() {
    override fun waits(): suspend () -> Unit =
        {
            untilOpen()
            untilOpen()
        }

    private suspend fun untilOpen() {
        while (open.get() == 0) opened()
    }
}

class InlinedWaitModel : WaitUntilOpenModel() {
    override fun waits(): suspend () -> Unit =
        {
            untilOpen()
            untilOpen()
        }

    private suspend inline fun untilOpen() {
        while (open.get() == 0) opened()
    }
}

/**
 * What Lincheck (4.0) cannot follow: a suspending lambda with a wait inlined in it that finds nothing to wait for. Lincheck counts the call and the
 * return of an inlined function by where its local variables begin and end, and the compiler writes those of a function that waits twice: up to the
 * wait, and from where it is resumed. The way past the wait leaves the first and ends in the second, so it counts one call and two returns. The
 * operation's own frame makes up for one return too many, which is why there are two waits here; at the next the model ends with an error of
 * Lincheck's own ("Shadow stack cannot be empty") that says nothing of the code under it. Lincheck leaves suspending functions out of that count, but
 * not lambdas: one that a model runs calls a function that is not inlined.
 */
class LincheckInlinedWaitLincheckTest {
    private fun options() =
        ModelCheckingOptions()
            .iterations(0)
            .invocationsPerIteration(200)
            .addCustomScenario {
                parallel {
                    thread {
                        actor(WaitUntilOpenModel::open)
                        actor(WaitUntilOpenModel::goesToWait)
                    }
                    thread { }
                }
            }

    @Test
    fun aWaitInAFunctionOfItsOwnIsFollowed() = options().check(WaitInAFunctionModel::class.java)

    /** When this is red, Lincheck follows it, and what a lambda waits in may be inlined. */
    @Test
    fun aWaitInlinedInALambdaIsNot() {
        val said = assertFailsWith<LincheckAssertionError> { options().check(InlinedWaitModel::class.java) }
        assertContains(said.message.orEmpty(), "Shadow stack cannot be empty")
    }
}
