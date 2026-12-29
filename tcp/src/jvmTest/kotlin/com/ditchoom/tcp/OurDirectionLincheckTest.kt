package com.ditchoom.tcp

import org.jetbrains.lincheck.LincheckAssertionError
import org.jetbrains.lincheck.datastructures.ModelCheckingOptions
import org.jetbrains.lincheck.datastructures.Operation
import org.jetbrains.lincheck.datastructures.Validate
import java.util.concurrent.atomic.AtomicInteger
import kotlin.coroutines.Continuation
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.coroutines.startCoroutine
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertFailsWith

/**
 * Two `closeWrite`s of one connection at once, over the real [OurDirection]; the first goodbye may fail before a byte of it left. In every order
 * the goodbye goes out once at most, each caller is answered, and one that is told "done" was told after it went.
 *
 * [LooksWhetherItEndedModel] is the control: a goodbye sent by whoever sees that none went yet. It must fail.
 */
abstract class OurDirectionModel {
    protected val sent = AtomicInteger()
    private val asked = AtomicInteger()
    private val answered = AtomicInteger()
    private val early = AtomicInteger()
    private val toFail = AtomicInteger()

    protected abstract suspend fun end(send: () -> Unit)

    private fun goodbye() {
        if (toFail.getAndSet(0) != 0) throw IllegalStateException("not a byte left")
        sent.incrementAndGet()
    }

    private suspend fun ends() = end(::goodbye)

    @Operation(runOnce = true)
    fun theFirstGoodbyeFails() = toFail.set(1)

    @Operation
    fun closeWrite() {
        asked.incrementAndGet()
        val call: suspend () -> Unit = ::ends
        call.startCoroutine(
            Continuation(EmptyCoroutineContext) { how ->
                answered.incrementAndGet()
                if (how.isSuccess && sent.get() == 0) early.incrementAndGet()
            },
        )
    }

    @Validate
    fun oneGoodbyeAndEveryCallerIsAnswered() {
        check(sent.get() <= 1) { "${sent.get()} goodbyes" }
        check(answered.get() == asked.get()) { "${asked.get() - answered.get()} callers wait for ever" }
        check(early.get() == 0) { "told that our direction ended before the goodbye went" }
    }
}

class RealOurDirectionModel : OurDirectionModel() {
    private val direction = OurDirection()

    override suspend fun end(send: () -> Unit) =
        direction.endWith(abort = { }) { begins ->
            send()
            begins()
        }
}

class LooksWhetherItEndedModel : OurDirectionModel() {
    private val ended = AtomicInteger()

    override suspend fun end(send: () -> Unit) {
        if (ended.get() != 0) return
        send()
        ended.set(1)
    }
}

private fun options(firstFails: Boolean) =
    ModelCheckingOptions()
        .iterations(0)
        .invocationsPerIteration(3_000)
        .addCustomScenario {
            if (firstFails) initial { actor(OurDirectionModel::theFirstGoodbyeFails) }
            parallel {
                thread { actor(OurDirectionModel::closeWrite) }
                thread { actor(OurDirectionModel::closeWrite) }
            }
        }

class OurDirectionLincheckTest {
    @Test
    fun twoCloseWritesSendOneGoodbye() = options(firstFails = false).check(RealOurDirectionModel::class.java)

    @Test
    fun aGoodbyeThatFailedBeforeItBeganIsTheNextCallers() = options(firstFails = true).check(RealOurDirectionModel::class.java)
}

class LooksWhetherItEndedLincheckTest {
    @Test
    fun aGoodbyeSentByWhoeverSeesNoneIsCaught() {
        val found = assertFailsWith<LincheckAssertionError> { options(firstFails = false).check(LooksWhetherItEndedModel::class.java) }
        assertContains(found.stackTraceToString(), "2 goodbyes")
    }
}
