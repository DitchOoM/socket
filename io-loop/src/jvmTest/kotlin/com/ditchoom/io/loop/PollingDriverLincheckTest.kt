package com.ditchoom.io.loop

import org.jetbrains.lincheck.LincheckAssertionError
import org.jetbrains.lincheck.datastructures.ModelCheckingOptions
import org.jetbrains.lincheck.datastructures.Operation
import org.jetbrains.lincheck.datastructures.Validate
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertFailsWith

/**
 * [PollingDriver]'s sleep model checked: other threads submit work, poke and arm a deadline earlier than the one the loop
 * sleeps until, while the loop runs passes through the driver and the driver decides whether to block. The poller blocks
 * by throwing [Parked] out of the driver's wait, which leaves the port asleep as a real block does; a later turn ends the
 * block only once a wake was delivered. [Validate] checks, once every other thread is done: a loop still blocked with no
 * wake owed has nothing pending, or that news would never be seen.
 *
 * Two controls MUST fail; if one passes, this check no longer reaches the news it names. [WaitsWithoutTheSleepWord] blocks
 * in the poller without publishing its sleep through the port: news while it decides to block. [ReadsNextDueTwice] waits
 * on a second reading of the next deadline, not the one it published: a deadline disarmed between the readings leaves it
 * waiting past the time arming threads are told it wakes at, and a later arming does not wake it.
 */
abstract class PollingDriverSleepModel {
    protected class Item : InboxItem<Item>() {
        override fun self() = this
    }

    /** What the model's poller throws where a real one would block. */
    private class Parked : RuntimeException()

    private val wakes = AtomicInteger()

    /** Loop thread only: the wakes delivered when the turn began; one since then ends a wait at once, as a selector's does. */
    private var wakesAtTurn = 0

    /** Loop thread only: what the last wait that blocked was timed to. */
    private var waitedUntil = NextDue.None

    protected val poller =
        object : Poller {
            override fun add(
                socket: SocketRef,
                token: Int,
            ) = error("no sockets")

            override fun remove(token: Int) = error("no sockets")

            override fun interest(
                token: Int,
                write: WriteInterest,
            ) = error("no sockets")

            override fun await(
                until: NextDue,
                ready: ReadyTokens,
                now: Nanos,
            ): WakeCause {
                if (wakes.get() != wakesAtTurn) return WakeCause.Woken
                if (until.fold(none = { false }, due = { it <= now.value })) return WakeCause.Deadline
                waitedUntil = until
                throw Parked()
            }

            override fun wake() {
                wakes.incrementAndGet()
            }

            override fun close() = Unit
        }

    protected val port =
        LoopPort<Item, Unit>(
            poller,
            {},
            object : PortWork<Item, Unit> {
                override fun run(
                    work: Item,
                    port: LoopPort<Item, Unit>,
                ) = Unit

                override fun gone(
                    work: Item,
                    end: Unit,
                ) = Unit
            },
        )

    protected val time = LoopTime { Nanos(NOW) }
    protected val ready = ReadyTokens(4)

    protected val pass =
        object : LoopPass {
            override fun pass(now: Nanos): NextDue {
                port.fireDue(now)
                port.runWork()
                port.endPass()
                return port.nextDue(now)
            }

            override fun passed(
                began: Nanos,
                ended: Nanos,
            ) = AfterPass.Wait

            override fun skipped() = SkippedSleep.Pass

            override fun failed(failure: Throwable) = throw failure
        }

    /** Loop thread only: blocked in the poller, and the wakes counted when it blocked. */
    private var blocked = false
    private var wakesWhenBlocked = 0
    private var sleptUntil = NextDue.None

    @Volatile
    private var finished = false

    /** The loop sleeps until LATER, so an arm at EARLIER must wake it. */
    private val later = port.arm(Nanos(LATER)) {}

    /** One wait between passes, after a pass that left [next]; what a real driver does there. */
    protected abstract fun sleep(next: NextDue)

    @Operation
    fun submit() = port.submit(Item())

    @Operation
    fun poke() = port.poke()

    @Operation
    fun armEarlier() {
        port.arm(Nanos(EARLIER)) {}
    }

    @Operation
    fun disarmLater() {
        later.disarm()
    }

    @Operation
    fun armEvenLater() {
        port.arm(Nanos(EVEN_LATER)) {}
    }

    @Operation(nonParallelGroup = LOOP)
    fun loopTurn() {
        if (blocked) {
            if (wakes.get() == wakesWhenBlocked) return
            blocked = false
            // The wait returned: what the driver does after it.
            port.endSleep()
        }
        wakesAtTurn = wakes.get()
        val next = pass.pass(Nanos(NOW))
        try {
            sleep(next)
        } catch (_: Parked) {
            blocked = true
            wakesWhenBlocked = wakesAtTurn
            sleptUntil = waitedUntil
        }
    }

    @Operation(nonParallelGroup = LOOP)
    fun finish() {
        finished = true
    }

    @Validate
    fun aBlockedLoopIsWokenForNews() {
        if (!finished || !blocked || wakes.get() != wakesWhenBlocked) return
        check(port.runWork() == 0) { "work waits while the loop sleeps un-woken: lost wakeup" }
        val earlier = port.nextDue(Nanos(NOW)).fold(none = { false }, due = { due -> sleptUntil.fold(none = { true }, due = { due < it }) })
        check(!earlier) { "a deadline earlier than the loop's sleep waits while it sleeps un-woken: lost wakeup" }
        check(port.beginSleep(sleptUntil) == SleepPlan.Await) { "a poke waits while the loop sleeps un-woken: lost wakeup" }
    }

    protected companion object {
        const val NOW = 0L
        const val EARLIER = 50L
        const val LATER = 100L
        const val EVEN_LATER = 200L
    }
}

private const val LOOP = "loop"

class PollingDriverHonestModel : PollingDriverSleepModel() {
    private val driver = PollingDriver(poller, port, time, ready)

    override fun sleep(next: NextDue) {
        driver.sleep(pass, next, Nanos(NOW))
    }
}

class WaitsWithoutTheSleepWord : PollingDriverSleepModel() {
    override fun sleep(next: NextDue) {
        poller.await(next, ready, Nanos(NOW))
    }
}

class ReadsNextDueTwice : PollingDriverSleepModel() {
    override fun sleep(next: NextDue) {
        when (port.beginSleep(next)) {
            SleepPlan.Await -> poller.await(port.nextDue(Nanos(NOW)), ready, Nanos(NOW))
            SleepPlan.Skip -> port.endSleep()
        }
    }
}

private fun driverOptions(): ModelCheckingOptions =
    ModelCheckingOptions()
        .iterations(0)
        .invocationsPerIteration(5000)
        .addCustomScenario {
            parallel {
                thread {
                    actor(PollingDriverSleepModel::loopTurn)
                    actor(PollingDriverSleepModel::loopTurn)
                    actor(PollingDriverSleepModel::loopTurn)
                }
                thread { actor(PollingDriverSleepModel::submit) }
                thread { actor(PollingDriverSleepModel::poke) }
            }
            post { actor(PollingDriverSleepModel::finish) }
        }.addCustomScenario {
            parallel {
                thread {
                    actor(PollingDriverSleepModel::loopTurn)
                    actor(PollingDriverSleepModel::loopTurn)
                }
                thread {
                    actor(PollingDriverSleepModel::armEarlier)
                    actor(PollingDriverSleepModel::submit)
                }
            }
            post { actor(PollingDriverSleepModel::finish) }
        }.addCustomScenario {
            parallel {
                thread {
                    actor(PollingDriverSleepModel::loopTurn)
                    actor(PollingDriverSleepModel::loopTurn)
                }
                thread {
                    actor(PollingDriverSleepModel::disarmLater)
                    actor(PollingDriverSleepModel::armEvenLater)
                }
            }
            post { actor(PollingDriverSleepModel::finish) }
        }

class PollingDriverLincheckTest {
    @Test
    fun workPokesAndEarlierDeadlinesNeverLeaveTheDriversLoopAsleep() {
        driverOptions().check(PollingDriverHonestModel::class.java)
    }

    @Test
    fun aDriverThatBlocksWithoutThePortsSleepWordSleepsThroughNews() {
        val failure = assertFailsWith<LincheckAssertionError> { driverOptions().check(WaitsWithoutTheSleepWord::class.java) }
        assertContains(failure.message.orEmpty(), "lost wakeup")
    }

    @Test
    fun aDriverThatWaitsOnASecondReadingOfTheNextDeadlineSleepsThroughALaterArming() {
        val failure = assertFailsWith<LincheckAssertionError> { driverOptions().check(ReadsNextDueTwice::class.java) }
        assertContains(failure.message.orEmpty(), "lost wakeup")
    }
}
