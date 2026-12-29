package com.ditchoom.quic.quiche.core.sched

import com.ditchoom.quic.quiche.caughtSaying
import com.ditchoom.quic.quiche.core.testing.StillClock
import com.ditchoom.quic.quiche.shortModel
import org.jetbrains.lincheck.datastructures.Operation
import org.jetbrains.lincheck.datastructures.Validate
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlin.test.Test
import kotlin.time.Duration.Companion.seconds

/**
 * Two connections ask for their loops' pool as the set of loops closes, over the real [PoolSlot]. In every order the pools they have are
 * stopped once the set closed, and before that both have the same one.
 *
 * [MakesItBesideTheCloseModel] is the control: a slot that looks whether it is closed, and keeps what it made a step later. It must fail.
 */
abstract class PoolSlotModel {
    private val given = ConcurrentLinkedQueue<Any>()

    protected abstract fun ask(): Any

    protected abstract fun close()

    protected abstract fun isStopped(pool: Any): Boolean

    @Operation
    fun aConnectionAsks() {
        given += ask()
    }

    @Operation(runOnce = true)
    fun theSetCloses() = close()

    @Validate
    fun everyPoolIsStoppedOnceTheSetIs() {
        val before = given.toSet().size
        close()
        check(given.all(::isStopped)) { "a pool of $before goes on after its loops closed" }
    }
}

class RealPoolSlotModel : PoolSlotModel() {
    private val slot = PoolSlot(HandlerThreads.Driven(1), "lincheck", 1.seconds, StillClock)

    override fun ask(): Any = slot.pool(::testContained)

    override fun close() = slot.stop()

    override fun isStopped(pool: Any): Boolean = (pool as HandlerPool).life() is PoolLife.Stopped
}

class MakesItBesideTheCloseModel : PoolSlotModel() {
    private class Pool {
        val stopped = AtomicBoolean()
    }

    private val made = AtomicReference<Pool>()
    private val closed = AtomicBoolean()

    override fun ask(): Any {
        val pool = Pool()
        if (closed.get()) pool.stopped.set(true) else made.compareAndSet(null, pool)
        return made.get() ?: pool
    }

    override fun close() {
        if (closed.getAndSet(true)) return
        made.get()?.stopped?.set(true)
    }

    override fun isStopped(pool: Any): Boolean = (pool as Pool).stopped.get()
}

private fun options() =
    shortModel().addCustomScenario {
        parallel {
            thread { actor(PoolSlotModel::aConnectionAsks) }
            thread { actor(PoolSlotModel::aConnectionAsks) }
            thread { actor(PoolSlotModel::theSetCloses) }
        }
    }

class PoolSlotLincheckTest {
    @Test
    fun noPoolGoesOnAfterItsLoopsClosed() = options().check(RealPoolSlotModel::class.java)
}

class MakesItBesideTheCloseLincheckTest {
    @Test
    fun aPoolMadeBesideTheCloseIsCaught() =
        caughtSaying("goes on after its loops closed") { options().check(MakesItBesideTheCloseModel::class.java) }
}
