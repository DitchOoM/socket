// kotlinx offers no public way to give a dispatcher the time of another one: `delay` looks for Delay on the coroutine's own dispatcher, and
// without it waits in real time. Nothing of it shows in this file's own API.
@file:OptIn(ExperimentalCoroutinesApi::class, InternalCoroutinesApi::class)

package com.ditchoom.io.testkit

import com.ditchoom.io.ExperimentalIoApi
import kotlinx.coroutines.CancellableContinuation
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineName
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Delay
import kotlinx.coroutines.DisposableHandle
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.InternalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.Runnable
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.withContext
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.resume
import kotlin.time.Duration.Companion.minutes

/** One open of something its caller must close, in a world of its own: what [cancelledAtEveryStep] opens again and again. */
@ExperimentalIoApi
public interface OpenCase<T> {
    /** The open under test. */
    public suspend fun open(): T

    /** What a caller does with an [opened] it was given: closes it, or nothing when the open answered a failure. */
    public suspend fun close(opened: T)

    /** What is still open in this world, each in words a failure shows: sockets, streams, sessions, dials that go on, lent buffers. */
    public fun leftOpen(): List<String>

    /**
     * What was ended more than once, in the same words. No default: a world that does not count the ends cannot say that nothing was ended
     * twice, and an empty list written for it would report exactly that.
     */
    public fun endedTwice(): List<String>
}

/**
 * Cancels the caller of an open at every step the open takes, and requires that nothing is left of it: what the open made is either
 * the caller's, who closes it, or was closed by the open, once, and no coroutine it started still runs.
 *
 * A step is one turn of a coroutine on the dispatcher given to [world], which must put everything it starts there: a cancel is tried
 * only between turns of that dispatcher, so a world that wakes the open from another one fails. Each step is tried twice, with a new world each
 * time: the cancel comes just before the step, when the answer it brings is already on its way (a value given to a cancelled caller is
 * dropped where nobody can close it), and just after it, while the caller waits for the next. After every cancel the world runs on for
 * two minutes of virtual time.
 *
 * ```
 * @Test fun aCancelledDialLeavesNoSocket() = runTest {
 *     cancelledAtEveryStep { on ->
 *         val net = FakeNetwork(this, dispatcher = on)
 *         net.host("server") { launch { ChatServer(net).serve(7000) } }
 *         object : OpenCase<Outcome<TcpConnection>> {
 *             override suspend fun open() = net.connect(Dial("server", 7000))
 *             override suspend fun close(opened: Outcome<TcpConnection>) = opened.fold({ it.close() }, { })
 *             override fun leftOpen() = List(net.liveLinks) { "a stream" }
 *         }
 *     }
 * }
 * ```
 *
 * Real threads and real sockets are not stepped. An open that does not end by itself within that time fails the test, as does one that goes on
 * after its caller was cancelled, also when it was cancelled and does not end. A coroutine is the open's when its parent is, or when it has none
 * that ran here and a turn of the open's started it. Every turn ends with a look at the job trees of the test and of its `backgroundScope`, so a
 * coroutine the open started without a turn ever (`UNDISPATCHED`, `Dispatchers.Unconfined`) is found too; one in a scope of the world's own,
 * whose job hangs under neither, is found only once it had a turn.
 *
 * @return how many steps the open took, so a test can say that there was more than the first one.
 */
@ExperimentalIoApi
public suspend fun <T> TestScope.cancelledAtEveryStep(world: suspend (on: CoroutineDispatcher) -> OpenCase<T>): Int {
    val found = ArrayList<String>()
    var step = 0
    while (true) {
        step++
        for (side in Side.entries) {
            val steps =
                Steps(
                    StandardTestDispatcher(testScheduler),
                    step,
                    side,
                    listOfNotNull(coroutineContext[Job], backgroundScope.coroutineContext[Job]),
                )
            val case = world(steps)
            val caller =
                backgroundScope.launch(steps, start = CoroutineStart.LAZY) {
                    val opened = case.open()
                    steps.answered()
                    withContext(NonCancellable) { case.close(opened) }
                }
            steps.follow(caller)
            advanceTimeBy(SETTLE)
            runCurrent()
            val wasCut = steps.wasCut
            val where = if (wasCut) "cancelled $side step $step" else "not cancelled"
            if (steps.wokenBeside) throw AssertionError(BESIDE)
            if (caller.isCompleted) {
                steps.stillRunning(caller).let { if (it.isNotEmpty()) found += "$where: still running: ${it.joinToString()}" }
            } else {
                found += "$where: the open has not ended after $SETTLE" + steps.whyNotEnded()
            }
            case.leftOpen().let { if (it.isNotEmpty()) found += "$where: still open: ${it.joinToString()}" }
            case.endedTwice().let { if (it.isNotEmpty()) found += "$where: ended twice: ${it.joinToString()}" }
            caller.cancel()
            if (!wasCut && side == Side.Before) {
                if (found.isNotEmpty()) throw AssertionError(found.joinToString("\n", prefix = "An open whose caller is\n"))
                return step - 1
            }
        }
    }
}

/** How long an open and what it leaves are watched, on the test's own clock. */
private val SETTLE = 2.minutes

private const val BESIDE =
    "The world woke the open from a coroutine that does not run on the dispatcher it was given. No cancel is tried between " +
        "the turns of such a coroutine, so what is lost there is not found: start everything on `on` (launch(on), FakeNetwork(this, dispatcher = on))."

/** Where the cancel falls: with the step's answer on its way, or once the step has run. */
private enum class Side {
    Before,
    After,
    ;

    override fun toString(): String = name.lowercase()
}

/** The test's scheduler, counting the turns it runs, and cancelling the followed caller on one [side] of turn [at]. */
private class Steps(
    private val inner: TestDispatcher,
    private val at: Int,
    private val side: Side,
    /** The jobs whose trees hold what the open starts: the test's, and its background scope's. */
    private val roots: List<Job>,
) : CoroutineDispatcher(),
    Delay {
    private sealed interface Following {
        /** The world is being made: its turns are not the open's. */
        data object Nobody : Following

        class Opening(
            val caller: Job,
            val turns: Int,
        ) : Following

        /** The caller has its answer. */
        data object Answered : Following

        data object Cut : Following
    }

    /** Whose code runs now, as far as this dispatcher knows. */
    private enum class Running { Beside, World, Open }

    private var following: Following = Following.Nobody
    private var running = Running.Beside

    /** Every coroutine that had a turn here, by whose it is. */
    private val owners = HashMap<Job, Running>()
    private val names = HashMap<Job, String>()

    val wasCut: Boolean get() = following === Following.Cut

    var wokenBeside = false
        private set

    fun follow(caller: Job) {
        // Whatever is in the trees by now is the world's or the test's.
        sweep(Running.World)
        following = Following.Opening(caller, turns = 0)
        owners[caller] = Running.Open
        during(Running.Open) { caller.start() }
    }

    fun answered() {
        if (!wasCut) following = Following.Answered
    }

    /** What the open started and is not over (also one that was cancelled and does not end), beside its [caller]. */
    fun stillRunning(caller: Job): List<String> =
        owners
            .filter { (job, whose) ->
                whose == Running.Open && job !== caller && !job.isCompleted
            }.map { (job, _) -> names[job] ?: "$job" }

    /** How often a coroutine of the world asked this dispatcher for a delay: none when every wait is on a dispatcher without [Delay]. */
    private var timersAsked = 0

    /** What to add to "has not ended": the cause that is known when no coroutine asked this dispatcher for time. */
    fun whyNotEnded(): String =
        if (timersAsked > 0) {
            ""
        } else {
            ": nothing in it asked the dispatcher for a delay, so it waits for an answer the world never gives, or on a dispatcher " +
                "that has no `Delay` (Unconfined, IO, Default), where `delay` runs in real time, which a virtual run never reaches"
        }

    /**
     * Every job below [roots] that no turn has named yet belongs to who ran when it was seen first: [whose], or, below a job already named, the
     * owner of that job. A coroutine that started `UNDISPATCHED` or on `Dispatchers.Unconfined` never has a turn here, but is in the tree.
     */
    private fun sweep(whose: Running) {
        for (root in roots) sweepBelow(root, owners[root] ?: whose)
    }

    private fun sweepBelow(
        parent: Job,
        parentOwner: Running,
    ) {
        for (child in parent.children) {
            val mine = owners.getOrPut(child) { parentOwner }
            sweepBelow(child, mine)
        }
    }

    override fun dispatch(
        context: CoroutineContext,
        block: Runnable,
    ) {
        if (following is Following.Opening && running == Running.Beside) wokenBeside = true
        val whose = ownerOf(context)
        inner.dispatch(
            context,
            Runnable {
                val now = following
                if (now is Following.Opening) following = Following.Opening(now.caller, now.turns + 1)
                during(whose) {
                    cutIf(Side.Before)
                    block.run()
                    cutIf(Side.After)
                }
            },
        )
    }

    /** Whose the coroutine of [context] is: its nearest known parent's, else, at its first turn, that of the code that started it. */
    private fun ownerOf(context: CoroutineContext): Running {
        val job = context[Job]
        if (job == null || job === NonCancellable) return running
        context[CoroutineName]?.let { names[job] = it.name }
        return owners.getOrPut(job) {
            generateSequence(job.parent) { it.parent }.firstNotNullOfOrNull { owners[it] }
                ?: if (running == Running.Open) Running.Open else Running.World
        }
    }

    override fun scheduleResumeAfterDelay(
        timeMillis: Long,
        continuation: CancellableContinuation<Unit>,
    ) {
        val due = invokeOnTimeout(timeMillis, Runnable { continuation.resume(Unit) }, continuation.context)
        continuation.invokeOnCancellation { due.dispose() }
    }

    override fun invokeOnTimeout(
        timeMillis: Long,
        block: Runnable,
        context: CoroutineContext,
    ): DisposableHandle {
        timersAsked++
        val whose = ownerOf(context)
        return inner.invokeOnTimeout(timeMillis, Runnable { during(whose) { block.run() } }, context)
    }

    private inline fun during(
        whose: Running,
        turn: () -> Unit,
    ) {
        val before = running
        running = whose
        try {
            turn()
            sweep(whose)
        } finally {
            running = before
        }
    }

    private fun cutIf(here: Side) {
        val now = following
        if (here != side || now !is Following.Opening || now.turns != at) return
        following = Following.Cut
        now.caller.cancel()
    }
}
