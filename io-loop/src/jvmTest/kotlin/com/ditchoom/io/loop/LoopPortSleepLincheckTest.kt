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
 * [LoopPort]'s sleep word model checked: other threads submit work, poke, and arm a deadline earlier than the one the
 * loop sleeps until, while the loop runs passes and decides whether to block. A loop that chose to block stays blocked
 * until something wakes it. [Validate] checks, once every other thread is done: a loop still blocked with no wake owed
 * has nothing pending (no work, no poke, no deadline earlier than its sleep), or that news would never be seen.
 *
 * [BlocksWhateverTheRecheckSays] is the control: a loop that publishes its sleep but blocks even when the re-check saw
 * news (the same as checking for news before publishing the sleep). It MUST fail; if it passes, this check no longer
 * reaches news that lands between the loop's last look and its sleep becoming visible.
 */
abstract class LoopPortSleepModel {
    private class Item : InboxItem<Item>() {
        override fun self() = this
    }

    private val wakes = AtomicInteger()

    private val poller =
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
            ): WakeCause = error("the model blocks by itself")

            override fun wake() {
                wakes.incrementAndGet()
            }

            override fun close() = Unit
        }

    private val port =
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
            time = { Nanos(NOW) },
        )

    /** Loop thread only: blocked in the poller, and the wakes counted when it blocked. */
    private var blocked = false
    private var wakesWhenBlocked = 0
    private var sleptUntil = NextDue.None

    @Volatile
    private var finished = false

    init {
        // The loop sleeps until LATER, so an arm at EARLIER must wake it.
        port.arm(Nanos(LATER)) {}
    }

    protected abstract fun blocksAnyway(): Boolean

    @Operation
    fun submit() = port.submit(Item())

    @Operation
    fun poke() = port.poke()

    @Operation
    fun armEarlier() {
        port.arm(Nanos(EARLIER)) {}
    }

    @Operation(nonParallelGroup = LOOP)
    fun loopPass() {
        if (blocked) {
            if (wakes.get() == wakesWhenBlocked) return
            blocked = false
            port.endSleep()
        }
        port.fireDue(Nanos(NOW))
        port.runWork()
        val next = port.nextDue(Nanos(NOW))
        // Counted before the sleep is published: a wake that lands before the loop blocks ends its next block at once,
        // as Selector.wakeup does.
        val before = wakes.get()
        val plan = port.beginSleep(next)
        if (plan == SleepPlan.Await || blocksAnyway()) {
            blocked = true
            wakesWhenBlocked = before
            sleptUntil = next
        } else {
            port.endSleep()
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

    private companion object {
        const val NOW = 0L
        const val EARLIER = 50L
        const val LATER = 100L
    }
}

private const val LOOP = "loop"

class LoopPortSleepHonestModel : LoopPortSleepModel() {
    override fun blocksAnyway() = false
}

class BlocksWhateverTheRecheckSays : LoopPortSleepModel() {
    override fun blocksAnyway() = true
}

private fun sleepOptions(): ModelCheckingOptions =
    ModelCheckingOptions()
        .iterations(0)
        .invocationsPerIteration(5000)
        .addCustomScenario {
            parallel {
                thread {
                    actor(LoopPortSleepModel::loopPass)
                    actor(LoopPortSleepModel::loopPass)
                    actor(LoopPortSleepModel::loopPass)
                }
                thread { actor(LoopPortSleepModel::submit) }
                thread { actor(LoopPortSleepModel::poke) }
            }
            post { actor(LoopPortSleepModel::finish) }
        }.addCustomScenario {
            parallel {
                thread {
                    actor(LoopPortSleepModel::loopPass)
                    actor(LoopPortSleepModel::loopPass)
                }
                thread {
                    actor(LoopPortSleepModel::armEarlier)
                    actor(LoopPortSleepModel::submit)
                }
            }
            post { actor(LoopPortSleepModel::finish) }
        }

class LoopPortSleepLincheckTest {
    @Test
    fun workPokesAndEarlierDeadlinesNeverLeaveALoopAsleep() {
        sleepOptions().check(LoopPortSleepHonestModel::class.java)
    }

    @Test
    fun aLoopThatBlocksDespiteTheRecheckSleepsThroughNews() {
        val failure = assertFailsWith<LincheckAssertionError> { sleepOptions().check(BlocksWhateverTheRecheckSays::class.java) }
        assertContains(failure.message.orEmpty(), "lost wakeup")
    }
}
