package com.ditchoom.quic.quiche.core.sched

import com.ditchoom.quic.quiche.LincheckBudget
import kotlinx.coroutines.Runnable
import org.jetbrains.lincheck.LincheckAssertionError
import org.jetbrains.lincheck.datastructures.ModelCheckingOptions
import org.jetbrains.lincheck.datastructures.Operation
import org.jetbrains.lincheck.datastructures.Validate
import java.util.IdentityHashMap
import java.util.concurrent.atomic.AtomicReference
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertFailsWith

/**
 * A lane's ring grows while its consumer takes a step, over the real [StepRing]: a full ring gets one step more. In every order the steps run
 * once, in their order, and a step that ran is held by nothing of the ring: what it captured (a call, its buffers) would stay with it.
 *
 * [CopiedCellsModel] is the control: the growth copies the slots, and clears what was taken by the time it is done. It must fail.
 */
abstract class StepRingModel {
    class Step(
        val number: Int,
    ) : Runnable {
        override fun run() = Unit
    }

    private val ran = ArrayList<Int>()

    abstract fun push(step: Step)

    /** The oldest step, given to [run]: whether there was one. */
    abstract fun take(run: (Runnable, CoroutineContext) -> Unit): Boolean

    protected abstract val ring: Any

    protected fun fill() = repeat(FULL) { push(Step(it)) }

    private fun takeOne(): Boolean = take { step, _ -> ran.add((step as Step).number) }

    @Operation(runOnce = true)
    fun oneMoreComes() = push(Step(FULL))

    @Operation(runOnce = true)
    fun oneIsTaken() = takeOne().let { }

    @Validate
    fun everyStepRanOnceAndIsGone() {
        while (takeOne()) Unit
        check(ran == (0..FULL).toList()) { "the steps ran as $ran" }
        check(!holdsAStep(ring, IdentityHashMap())) { "a step that ran is still held" }
    }

    /** Whether a [Step] can be reached from [from] through this module's objects, arrays and atomic references. */
    private fun holdsAStep(
        from: Any?,
        seen: IdentityHashMap<Any, Unit>,
    ): Boolean {
        if (from == null || seen.put(from, Unit) != null) return false
        if (from is Step) return true
        if (from is Array<*>) return from.any { holdsAStep(it, seen) }
        if (from is AtomicReference<*>) return holdsAStep(from.get(), seen)
        if (!from.javaClass.name.startsWith("com.ditchoom.")) return false
        return from.javaClass.declaredFields.any { field ->
            if (field.type.isPrimitive ||
                java.lang.reflect.Modifier
                    .isStatic(field.modifiers)
            ) {
                return@any false
            }
            field.isAccessible = true
            holdsAStep(field.get(from), seen)
        }
    }

    protected companion object {
        const val FULL = 8
    }
}

class RealStepRingModel : StepRingModel() {
    private val real = StepRing()
    override val ring: Any get() = real

    init {
        fill()
    }

    override fun push(step: Step) = real.push(step, EmptyCoroutineContext)

    override fun take(run: (Runnable, CoroutineContext) -> Unit): Boolean = real.takeInto(run)
}

class CopiedCellsModel : StepRingModel() {
    private class Cells {
        val slots = AtomicReference(arrayOfNulls<Any>(FULL))
        val head = AtomicReference(0)
        val tail = AtomicReference(0)
    }

    override val ring: Any get() = cells
    private val cells = Cells()

    init {
        fill()
    }

    override fun push(step: Step) {
        val t = cells.tail.get()
        val h = cells.head.get()
        var now = cells.slots.get()
        if (t - h == now.size) {
            val next = arrayOfNulls<Any>(now.size * 2)
            for (i in h until t) next[i % next.size] = now[i % now.size]
            cells.slots.set(next)
            now = next
            for (i in h until cells.head.get()) next[i % next.size] = null
        }
        now[t % now.size] = step
        cells.tail.set(t + 1)
    }

    override fun take(run: (Runnable, CoroutineContext) -> Unit): Boolean {
        val h = cells.head.get()
        if (h == cells.tail.get()) return false
        val now = cells.slots.get()
        val step = now[h % now.size]
        now[h % now.size] = null
        cells.head.set(h + 1)
        run(step as Runnable, EmptyCoroutineContext)
        return true
    }
}

private fun options() =
    ModelCheckingOptions()
        .iterations(0)
        .invocationsPerIteration(LincheckBudget.scaled(3_000))
        .addCustomScenario {
            parallel {
                thread { actor(StepRingModel::oneMoreComes) }
                thread { actor(StepRingModel::oneIsTaken) }
            }
        }

class StepRingLincheckTest {
    @Test
    fun aStepThatRanIsHeldByNothing() = options().check(RealStepRingModel::class.java)
}

class CopiedCellsLincheckTest {
    @Test
    fun aRingThatCopiesItsSlotsIsCaught() {
        val found = assertFailsWith<LincheckAssertionError> { options().check(CopiedCellsModel::class.java) }
        assertContains(found.stackTraceToString(), "a step that ran is still held")
    }
}
