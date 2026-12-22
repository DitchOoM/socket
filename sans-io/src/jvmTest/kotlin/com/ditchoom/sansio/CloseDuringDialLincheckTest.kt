package com.ditchoom.sansio

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.managed
import com.ditchoom.outcome.End
import com.ditchoom.outcome.EndCode
import com.ditchoom.outcome.Failure
import org.jetbrains.lincheck.datastructures.ModelCheckingOptions
import org.jetbrains.lincheck.datastructures.Operation
import org.jetbrains.lincheck.datastructures.Validate
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.coroutines.Continuation
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.coroutines.resume
import kotlin.coroutines.startCoroutine
import kotlin.coroutines.suspendCoroutine
import kotlin.test.Test
import kotlin.test.assertFails
import kotlin.time.Duration.Companion.seconds

/**
 * A close on one thread and a session's dials on another, model checked with real code: a dial fails and the plan dials again at once,
 * while the app closes. Whatever the order, a closed session is over: no dial that nobody answers keeps it.
 */
open class CloseDuringDialModel {
    private object ZeroClock : Clock {
        override fun now(): Nanos = Nanos(0)

        override suspend fun sleepUntil(time: Nanos) = Unit
    }

    /** Dials that never answer by themselves; the session gives one up, or the test fails it. */
    protected open class Silent : Transport {
        val pending = AtomicReference<Dial>(Dial.None)
        override val clock: Clock get() = ZeroClock
        override val memory: BufferFactory = BufferFactory.managed()

        override suspend fun run(session: Driven): Failure =
            suspendCoroutine { continuation ->
                val dial = Dial.Waiting(continuation)
                pending.set(dial)
                heed(session) { answer(dial, End.WeFinished) }
            }

        open fun heed(
            session: Driven,
            giveUp: LaneWake,
        ) = session.whenAbandoned(giveUp)

        fun answer(
            dial: Dial,
            end: Failure,
        ) {
            if (dial is Dial.Waiting && dial.answered.compareAndSet(0, 1)) dial.continuation.resume(end)
        }
    }

    sealed interface Dial {
        object None : Dial

        class Waiting(
            val continuation: Continuation<Failure>,
        ) : Dial {
            val answered = AtomicInteger()
        }
    }

    protected open fun transport(): Silent = Silent()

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
            Reconnect.with { _, _, now -> ReconnectDecision.retryAt(now) }.withBudget(100, 1.seconds),
        )
    private val over = AtomicInteger()
    private val closed = AtomicInteger()

    init {
        suspend { session.runOn(transport) }.startCoroutine(
            Continuation(EmptyCoroutineContext) {
                it.getOrThrow()
                over.incrementAndGet()
            },
        )
    }

    @Operation(nonParallelGroup = "network")
    fun theDialFails() = transport.answer(transport.pending.get(), End.PeerFinished)

    @Operation
    fun close() {
        closed.incrementAndGet()
        session.close(60.seconds, EndCode.None)
    }

    @Validate
    fun aClosedSessionIsOver() {
        if (closed.get() > 0) check(over.get() == 1) { "closed, and over ${over.get()} times" }
    }
}

/** The control: a transport that does not hear that its dial was given up. The check above must see the session hang. */
class DeafDialControl : CloseDuringDialModel() {
    private class Deaf : Silent() {
        override fun heed(
            session: Driven,
            giveUp: LaneWake,
        ) = Unit
    }

    override fun transport(): Silent = Deaf()
}

class CloseDuringDialLincheckTest {
    private fun options(): ModelCheckingOptions =
        ModelCheckingOptions()
            .threads(2)
            .actorsPerThread(2)
            .actorsBefore(0)
            .actorsAfter(0)
            .iterations(20)
            .invocationsPerIteration(1000)

    @Test
    fun aClosedSessionIsOverWhateverItsDialWasDoing() {
        options().check(CloseDuringDialModel::class.java)
    }

    @Test
    fun theModelSeesADialNobodyGivesUp() {
        val failure = assertFails { options().check(DeafDialControl::class.java) }
        check("over 0 times" in failure.toString()) { "it failed, but not on the hang: $failure" }
    }
}
