package com.ditchoom.file

import org.jetbrains.lincheck.LincheckAssertionError
import org.jetbrains.lincheck.datastructures.ModelCheckingOptions
import org.jetbrains.lincheck.datastructures.Operation
import org.jetbrains.lincheck.datastructures.Validate
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertFailsWith

/**
 * Two calls on a descriptor and two closes, over the real [Uses]: whatever the order, it is closed once, under no call, and no call has it
 * after.
 *
 * [ClosesUnderACallModel] is the control: a close that looks whether a call is under way and then closes. It must fail.
 */
internal abstract class UsesModel {
    private val inside = AtomicInteger()
    private val closed = AtomicInteger()
    private val wrong = AtomicInteger()

    protected abstract fun enter(): Boolean

    protected abstract fun leave(): Boolean

    protected abstract fun closing(): Uses.Close

    private fun closeIt() {
        if (inside.get() != 0) wrong.incrementAndGet()
        closed.incrementAndGet()
    }

    @Operation
    fun calls() {
        if (!enter()) return
        inside.incrementAndGet()
        if (closed.get() != 0) wrong.incrementAndGet()
        inside.decrementAndGet()
        if (leave()) closeIt()
    }

    @Operation
    fun closes() {
        if (closing() == Uses.Close.Now) closeIt()
    }

    @Validate
    fun closedOnceUnderNoCall() {
        check(wrong.get() == 0) { "closed under a call, or used after the close" }
        check(closed.get() == 1) { "closed ${closed.get()} times" }
    }
}

internal class RealUsesModel : UsesModel() {
    private val uses = Uses()

    override fun enter() = uses.enter()

    override fun leave() = uses.leave()

    override fun closing() = uses.close()
}

internal class ClosesUnderACallModel : UsesModel() {
    private val calls = AtomicInteger()
    private val closing = AtomicInteger()

    override fun enter(): Boolean {
        if (closing.get() != 0) return false
        calls.incrementAndGet()
        return true
    }

    override fun leave(): Boolean = calls.decrementAndGet() == 0 && closing.compareAndSet(1, 2)

    override fun closing(): Uses.Close {
        if (!closing.compareAndSet(0, 1)) return Uses.Close.Already
        return if (calls.get() == 0 && closing.compareAndSet(1, 2)) Uses.Close.Now else Uses.Close.WithTheLast
    }
}

private fun options() =
    ModelCheckingOptions()
        .iterations(0)
        .invocationsPerIteration(3_000)
        .addCustomScenario {
            parallel {
                thread { repeat(2) { actor(UsesModel::calls) } }
                thread { actor(UsesModel::calls) }
                thread { repeat(2) { actor(UsesModel::closes) } }
            }
        }

class UsesLincheckTest {
    @Test
    fun aDescriptorIsClosedOnceUnderNoCall() = options().check(RealUsesModel::class.java)
}

class ClosesUnderACallLincheckTest {
    @Test
    fun aCloseUnderACallIsCaught() {
        assertFailsWith<LincheckAssertionError> { options().check(ClosesUnderACallModel::class.java) }.let { }
    }
}
