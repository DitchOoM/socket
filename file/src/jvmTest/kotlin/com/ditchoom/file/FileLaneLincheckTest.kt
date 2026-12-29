package com.ditchoom.file

import com.ditchoom.outcome.Outcome
import kotlinx.coroutines.Dispatchers
import org.jetbrains.lincheck.LincheckAssertionError
import org.jetbrains.lincheck.datastructures.ModelCheckingOptions
import org.jetbrains.lincheck.datastructures.Operation
import org.jetbrains.lincheck.datastructures.Validate
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertFailsWith

/**
 * A lane of one place and two callers, one of whom comes twice. In every order one call at a time is in it, a caller is told that the lane is
 * full only when a call that got in was there while it asked, and the place is free at the end.
 *
 * [CountsThenLooksModel] is the control: a lane that counts a call first and takes it off when it was one too many. It must fail.
 */
abstract class FileLaneModel {
    private class Call(
        val from: Int,
        val to: Int,
        val gotIn: Boolean,
    )

    private val time = AtomicInteger()
    private val inside = AtomicInteger()
    private val together = AtomicInteger()
    private val calls = ConcurrentLinkedQueue<Call>()

    protected abstract fun run(call: () -> Unit): Boolean

    protected abstract fun busy(): Int

    @Operation
    fun aCallComes() {
        val from = time.incrementAndGet()
        val gotIn =
            run {
                if (inside.incrementAndGet() > 1) together.incrementAndGet()
                inside.decrementAndGet()
            }
        calls += Call(from, time.incrementAndGet(), gotIn)
    }

    @Validate
    fun onlyACallThatGotInKeepsAnotherOut() {
        check(together.get() == 0) { "two calls in a lane of one" }
        for (out in calls.filter { !it.gotIn }) {
            check(calls.any { it.gotIn && it.from < out.to && out.from < it.to }) { "told that the lane is full, and nobody was in it" }
        }
        check(busy() == 0) { "${busy()} places are never free again" }
    }
}

class RealFileLaneModel : FileLaneModel() {
    private val lane = FileLane(Dispatchers.Unconfined, 1)

    override fun run(call: () -> Unit): Boolean =
        lane
            .beside {
                call()
                Outcome.Ok
            }.fold({ true }, { false })

    override fun busy(): Int = lane.busy
}

class CountsThenLooksModel : FileLaneModel() {
    private val count = AtomicInteger()

    override fun run(call: () -> Unit): Boolean {
        if (count.incrementAndGet() > 1) {
            count.decrementAndGet()
            return false
        }
        call()
        count.decrementAndGet()
        return true
    }

    override fun busy(): Int = count.get()
}

private fun options() =
    ModelCheckingOptions()
        .iterations(0)
        .invocationsPerIteration(4_000)
        .addCustomScenario {
            parallel {
                thread {
                    actor(FileLaneModel::aCallComes)
                    actor(FileLaneModel::aCallComes)
                }
                thread { actor(FileLaneModel::aCallComes) }
            }
        }

class FileLaneLincheckTest {
    @Test
    fun onlyACallThatGotInKeepsAnotherOut() = options().check(RealFileLaneModel::class.java)
}

class CountsThenLooksLincheckTest {
    @Test
    fun aRefusedCallThatTakesThePlaceForAMomentIsCaught() {
        val found = assertFailsWith<LincheckAssertionError> { options().check(CountsThenLooksModel::class.java) }
        assertContains(found.stackTraceToString(), "nobody was in it")
    }
}
