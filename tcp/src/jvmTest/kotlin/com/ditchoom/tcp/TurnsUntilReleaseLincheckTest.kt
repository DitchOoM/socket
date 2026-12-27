package com.ditchoom.tcp

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.Runnable
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import org.jetbrains.lincheck.LincheckAssertionError
import org.jetbrains.lincheck.datastructures.ModelCheckingOptions
import org.jetbrains.lincheck.datastructures.Operation
import org.jetbrains.lincheck.datastructures.Validate
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.coroutines.Continuation
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.resume
import kotlin.coroutines.suspendCoroutine
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertFailsWith

/**
 * One is in its turn, another waits for its own. Then the first leaves, somebody cancels the second and the connection is released, in every
 * order: what was held is freed once, after the last turn, and nobody used it after that.
 *
 * Two controls MUST fail, both rules this code had: [LooksOnceItLeft] frees from a turn that ended when it finds the lock free, which a waiter
 * that is cancelled as it is handed the lock prevents; [LooksBeforeItLeaves] looks for a release while it still has the lock, and one that comes
 * between the look and the unlock finds it taken.
 */
abstract class TurnsModel {
    private object Here : CoroutineDispatcher() {
        override fun dispatch(
            context: CoroutineContext,
            block: Runnable,
        ) = block.run()
    }

    /** The thread the waiter runs on, which gets to it some time after it was handed the turn: [theOtherRuns]. */
    private class Later : CoroutineDispatcher() {
        val block = AtomicReference<Runnable>()

        override fun dispatch(
            context: CoroutineContext,
            block: Runnable,
        ) = this.block.set(block)
    }

    private val later = Later()
    private val freed = AtomicInteger()
    private val released = AtomicInteger()
    private val inside = AtomicReference<Continuation<Unit>>()
    private val waiter = AtomicReference<Job>()

    protected fun freedNow() {
        freed.incrementAndGet()
    }

    /** [call] in a turn, or nothing once it was released. */
    protected abstract suspend fun turn(call: suspend () -> Unit)

    protected abstract fun releaseIt()

    /** The frame that waited never ends: kotlinx ends one with a short spin, which the model checker takes for a hang. */
    private suspend fun stay() = suspendCoroutine<Unit> { }

    private fun usedNow() = check(freed.get() == 0) { "used after it was freed" }

    private fun launched(
        on: CoroutineDispatcher,
        call: suspend () -> Unit,
    ): Job =
        CoroutineScope(on).launch(start = CoroutineStart.UNDISPATCHED) {
            try {
                turn(call)
            } catch (_: CancellationException) {
                // swallowed-cause-ok: the waiter that is cancelled; what it leaves behind is what the model looks at
            }
            stay()
        }

    @Operation(runOnce = true)
    fun oneBegins() {
        launched(Here) {
            suspendCoroutine { inside.set(it) }
            usedNow()
        }
    }

    @Operation(runOnce = true)
    fun anotherWaits() = waiter.set(launched(later) { usedNow() })

    @Operation(runOnce = true)
    fun oneLeaves() = inside.get().resume(Unit)

    @Operation(runOnce = true)
    fun cancelTheOther() = waiter.get().cancel()

    @Operation
    fun theOtherRuns() {
        val block = later.block.getAndSet(null) ?: return
        block.run()
    }

    @Operation(runOnce = true)
    fun release() {
        releaseIt()
        released.set(1)
    }

    @Validate
    fun freedOnceWhenReleased() =
        check(freed.get() == released.get()) { "released ${released.get()} times and freed ${freed.get()}: nobody is left to free it" }
}

class OneStateModel : TurnsModel() {
    private val turns =
        object : TurnsUntilRelease() {
            override fun free() = freedNow()
        }

    override suspend fun turn(call: suspend () -> Unit) = turns.use(released = { }) { call() }

    override fun releaseIt() = turns.releaseHeld()
}

abstract class ALockAndAFlag : TurnsModel() {
    protected val lock = Mutex()

    @Volatile
    protected var over = 0
    private var kept = 1

    protected fun freeInTheLock() {
        if (kept == 0) return
        kept = 0
        freedNow()
    }

    protected fun freeIfNobodyIsIn() {
        if (!lock.tryLock()) return
        freeInTheLock()
        lock.unlock()
    }

    override fun releaseIt() {
        over = 1
        freeIfNobodyIsIn()
    }
}

class LooksOnceItLeft : ALockAndAFlag() {
    override suspend fun turn(call: suspend () -> Unit) {
        lock.lock()
        try {
            if (over == 0) call()
        } finally {
            lock.unlock()
            if (over == 1) freeIfNobodyIsIn()
        }
    }
}

class LooksBeforeItLeaves : ALockAndAFlag() {
    override suspend fun turn(call: suspend () -> Unit) {
        lock.lock()
        try {
            if (over == 0) call()
        } finally {
            if (over == 1) freeInTheLock()
            lock.unlock()
        }
    }
}

class TurnsUntilReleaseLincheckTest {
    private fun options() =
        ModelCheckingOptions()
            .iterations(0)
            .minimizeFailedScenario(false)
            .invocationsPerIteration(5_000)
            .addCustomScenario {
                initial { actor(TurnsModel::oneBegins) }
                parallel {
                    thread { actor(TurnsModel::oneLeaves) }
                    thread { actor(TurnsModel::release) }
                }
            }.addCustomScenario {
                initial {
                    actor(TurnsModel::oneBegins)
                    actor(TurnsModel::anotherWaits)
                }
                parallel {
                    thread { actor(TurnsModel::oneLeaves) }
                    thread {
                        actor(TurnsModel::cancelTheOther)
                        actor(TurnsModel::theOtherRuns)
                    }
                    thread { actor(TurnsModel::release) }
                }
                post { actor(TurnsModel::theOtherRuns) }
            }

    @Test
    fun whatWasHeldIsFreedOnceWhicheverIsLast() = options().check(OneStateModel::class.java)

    @Test
    fun aLookAfterTheTurnLeavesItToAWaiterThatWasCancelled() = isCaught(LooksOnceItLeft::class.java)

    @Test
    fun aLookBeforeTheTurnEndsMissesTheReleaseAfterIt() = isCaught(LooksBeforeItLeaves::class.java)

    private fun isCaught(model: Class<out TurnsModel>) {
        val failure = assertFailsWith<LincheckAssertionError> { options().check(model) }
        assertContains(failure.message.orEmpty(), "nobody is left to free it")
    }
}
