package com.ditchoom.io.loop.testkit

import com.ditchoom.io.LookClock
import com.ditchoom.io.loop.AfterPass
import com.ditchoom.io.loop.InboxItem
import com.ditchoom.io.loop.LoopPass
import com.ditchoom.io.loop.LoopPort
import com.ditchoom.io.loop.LoopRecorder
import com.ditchoom.io.loop.LoopTime
import com.ditchoom.io.loop.Nanos
import com.ditchoom.io.loop.NextDue
import com.ditchoom.io.loop.PassDrivers
import com.ditchoom.io.loop.Poller
import com.ditchoom.io.loop.PollingDriver
import com.ditchoom.io.loop.PortWork
import com.ditchoom.io.loop.ReadyTokens
import com.ditchoom.io.loop.StuckWatch
import kotlinx.coroutines.Runnable
import kotlin.concurrent.atomics.AtomicInt
import kotlin.concurrent.atomics.AtomicReference

/**
 * The least loop the parts make: a [LoopPort] for work and deadlines, a [Poller] to block in, and passes that run what
 * is due and what was handed over, on a thread the [drivers]' driver runs. It is the suite's fake loop, the model a new
 * driver or poller is first plugged into, and the shape of a [LoopPass]:
 *
 * ```
 * class BusyPollDrivers : PassDrivers { override fun driver(...) = BusyPollDriver(...) }
 * class BusyPollLoopContractTests : LoopContract() {
 *     override fun poller(): Poller = SpinPoller()
 *     override fun loop(poller: Poller): LoopUnderTest = ReferenceLoop(poller, BusyPollDrivers()).started()
 * }
 * ```
 */
class ReferenceLoop(
    private val poller: Poller,
    drivers: PassDrivers = PollingDriver,
    clock: LoopTime = KitClock,
    recorder: LoopRecorder = LoopRecorder(),
    looks: LookClock = LookClock.Process,
) : LoopPass,
    LoopUnderTest {
    private val time = recorder.noting(clock)
    private val port = LoopPort(poller, {}, Kind, "reference-loop", time = time, recorder = recorder, looks = looks)

    /** Who hears that the loop is stuck. */
    val watch: StuckWatch get() = port.watch
    private val ready = ReadyTokens(READY_TOKENS)
    private val driver = drivers.driver(poller, port, time, ready)
    private var run = Run.Running
    private val stopped = AtomicInt(RUNNING)

    /** How the loop ended: asked to, or by work of the suite that threw. [stop] says the second where the suite called it. */
    private val ending = AtomicReference<Ending>(Ending.Asked)

    private sealed interface Ending {
        data object Asked : Ending

        class ByWork(
            val failure: Throwable,
        ) : Ending
    }

    private enum class Run { Running, Stopping }

    /** Starts the loop's thread. */
    fun started(): ReferenceLoop = also { startThread("reference-loop") { driver.drive(this) } }

    override fun pass(now: Nanos): NextDue {
        port.fireDue(now)
        port.runWork()
        port.endPass()
        return port.nextDue(now)
    }

    override fun passed(
        began: Nanos,
        ended: Nanos,
    ): AfterPass =
        when (run) {
            Run.Running -> AfterPass.Wait
            Run.Stopping -> {
                end()
                AfterPass.End
            }
        }

    /**
     * A pass of this loop runs only the suite's work: what that throws is the suite's failure. It is kept and thrown by [stop], where
     * the suite is on its own thread, not printed from the loop's.
     */
    override fun failed(failure: Throwable) {
        ending.store(Ending.ByWork(failure))
        end()
    }

    private fun end() {
        port.stop(Stopped)
        poller.close()
        stopped.store(STOPPED)
    }

    override fun work(
        onLoop: () -> Unit,
        gone: () -> Unit,
    ): HandedWork {
        val task = Task(onLoop, gone)
        return HandedWork { port.submit(task) }
    }

    override fun now(): Nanos = time.now()

    /** Hands the loop a marker; [TurnMark.await] returns when the loop ran it (see [markTurn]). */
    fun turn(): TurnMark = port.markTurn { signal -> Task(signal::ran, signal::gone) }

    override fun arm(
        due: Nanos,
        action: () -> Unit,
    ): Armed {
        val node = port.arm(due, Runnable { action() })
        return Armed { node.disarm() }
    }

    override fun stop() {
        if (stopped.load() != STOPPED) {
            port.submit(Task({ run = Run.Stopping }, {}))
            waitUntil("the reference loop stopped") { stopped.load() == STOPPED }
        }
        when (val how = ending.load()) {
            Ending.Asked -> Unit
            is Ending.ByWork -> throw IllegalStateException("the reference loop stopped by its work", how.failure)
        }
    }

    private class Task(
        val onLoop: () -> Unit,
        val gone: () -> Unit,
    ) : InboxItem<Task>() {
        override fun self(): Task = this
    }

    /** Why a reference loop stopped: it was asked to. */
    private object Stopped

    private object Kind : PortWork<Task, Stopped> {
        override fun run(
            work: Task,
            port: LoopPort<Task, Stopped>,
        ) = work.onLoop()

        override fun gone(
            work: Task,
            end: Stopped,
        ) = work.gone()
    }

    private companion object {
        const val READY_TOKENS = 64
        const val RUNNING = 0
        const val STOPPED = 1
    }
}
