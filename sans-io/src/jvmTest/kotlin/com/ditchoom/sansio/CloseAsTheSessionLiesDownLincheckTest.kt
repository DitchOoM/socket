package com.ditchoom.sansio

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.managed
import com.ditchoom.outcome.End
import com.ditchoom.outcome.EndCode
import com.ditchoom.outcome.Failure
import com.ditchoom.outcome.LossKind
import org.jetbrains.lincheck.datastructures.ModelCheckingOptions
import org.jetbrains.lincheck.datastructures.Operation
import org.jetbrains.lincheck.datastructures.Validate
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.coroutines.Continuation
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.coroutines.resume
import kotlin.coroutines.startCoroutine
import kotlin.coroutines.suspendCoroutine
import kotlin.test.Test
import kotlin.test.assertFails
import kotlin.time.Duration.Companion.seconds

/**
 * A close on one thread while the session, on another, has lost its dial and lies down until the next, model checked with real code. The time
 * of that dial never comes. Whatever the order, the close ends the session: its ring is not forgotten by a session that then sleeps.
 */
open class CloseAsTheSessionLiesDownModel {
    private object StandingClock : Clock {
        override fun now(): Nanos = Nanos(0)

        override suspend fun sleepUntil(time: Nanos): Unit = suspendCoroutine { }
    }

    /** Every dial fails at once; between two the session sleeps until it is rung. */
    protected open class NoServer : Transport {
        override val clock: Clock get() = StandingClock
        override val memory: BufferFactory = BufferFactory.managed()

        override suspend fun run(session: Driven): Failure = End.Lost(LossKind.Other)

        override suspend fun idle(
            until: Nanos,
            redial: Redial,
        ) {
            suspendCoroutine { sleeper ->
                val woken = AtomicBoolean()
                val wake = LaneWake { if (woken.compareAndSet(false, true)) sleeper.resume(Unit) }
                if (!heed(redial, wake)) wake.wake()
            }
            redial.disarm()
        }

        open fun heed(
            redial: Redial,
            wake: LaneWake,
        ): Boolean = redial.arm(wake)
    }

    protected open fun transport(): NoServer = NoServer()

    private val transport = transport()
    private val session =
        Session(
            object : MachineFactory {
                override fun machine(
                    session: Session,
                    link: LinkAttempt,
                ): Machine = throw LinkNotOpen()

                override fun verdict(end: Failure): Failure = end
            },
            Limits.Default.withMaxInFlightOps(4),
            Reconnect.with { _, _, now -> ReconnectDecision.retryAt(Nanos(now.raw + 1_000)) },
        )
    private val over = AtomicInteger()

    @Operation(runOnce = true)
    fun theSessionRuns() {
        suspend { session.runOn(transport) }.startCoroutine(
            Continuation(EmptyCoroutineContext) {
                it.getOrThrow()
                over.incrementAndGet()
            },
        )
    }

    @Operation(runOnce = true)
    fun close() = session.close(60.seconds, EndCode.None)

    @Validate
    fun aClosedSessionIsOver() = check(over.get() == 1) { "closed, and over ${over.get()} times" }
}

/** The control: a transport whose sleep nobody can end. The check above must see the session sleep on. */
class DeafSleepControl : CloseAsTheSessionLiesDownModel() {
    private class Deaf : NoServer() {
        override fun heed(
            redial: Redial,
            wake: LaneWake,
        ): Boolean = true
    }

    override fun transport(): NoServer = Deaf()
}

class CloseAsTheSessionLiesDownLincheckTest {
    private fun options(): ModelCheckingOptions =
        ModelCheckingOptions()
            .iterations(0)
            .invocationsPerIteration(5_000)
            .addCustomScenario {
                parallel {
                    thread { actor(CloseAsTheSessionLiesDownModel::theSessionRuns) }
                    thread { actor(CloseAsTheSessionLiesDownModel::close) }
                }
            }

    @Test
    fun aCloseEndsASessionThatIsAboutToSleep() {
        options().check(CloseAsTheSessionLiesDownModel::class.java)
    }

    @Test
    fun theModelSeesASleepThatNobodyEnds() {
        val failure = assertFails { options().check(DeafSleepControl::class.java) }
        check("over 0 times" in failure.toString()) { "it failed, but not on the sleep: $failure" }
    }
}
