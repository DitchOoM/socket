@file:OptIn(ExperimentalAtomicApi::class)

package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.io.loop.Queue
import com.ditchoom.io.loop.WorkInbox
import com.ditchoom.quic.QuicCloseCircumstance
import com.ditchoom.quic.quiche.core.conn.ConnWork
import com.ditchoom.quic.quiche.core.conn.Inside
import com.ditchoom.quic.quiche.core.life.ConnEnd
import com.ditchoom.quic.quiche.core.sched.ForeignStep
import com.ditchoom.quic.quiche.core.sched.HandlerSite
import com.ditchoom.quic.quiche.core.sched.NextPass
import com.ditchoom.quic.quiche.core.sched.QueuedOnce
import com.ditchoom.quic.quiche.core.sched.StepRing
import com.ditchoom.quic.quiche.core.stream.RunsInside
import com.ditchoom.quic.quiche.currentThreadId
import com.ditchoom.trace.BlockedLoop
import com.ditchoom.trace.Evidence
import com.ditchoom.trace.FlightEvidence
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Runnable
import kotlin.concurrent.Volatile
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.time.Duration.Companion.nanoseconds

/** Who runs an [InsideLane]'s steps. */
internal enum class StepsClaim {
    /** Nobody, and none waits. */
    Idle,

    /** Nobody yet: whoever queued the first step handed the lane to the connection. */
    Owed,

    /** One thread, which looks for steps again after it let go. */
    Running,
}

/** Whether an [InsideLane] spent its turn with steps left: they wait for the loop's next pass, and no turn before it runs one. */
private enum class TurnSpent { No, Yes }

/** What a step of an [InsideLane] finds of its connection. */
internal enum class StepPlace {
    /** The step runs inside: its streams' turns are there to use. */
    Inside,

    /** The connection ended: what its end kept is all there is. */
    AfterEnd,
}

/** Which steps a [LaneWork] runs: those a step from another thread handed over, or those a spent turn left. */
internal enum class LaneShare { Owed, Left }

/** What a lane hands its connection: a turn that runs its steps. */
internal class LaneWork(
    private val lane: InsideLane,
    private val turn: LaneShare,
) : ConnWork() {
    override fun run(inside: Inside) = inTurn()

    /** Inside. */
    fun inTurn() = lane.inTurn(turn)

    override fun gone(end: ConnEnd) = lane.gone(turn)
}

/** What the lane takes from its connection, which a test drives in a chosen order. */
internal interface LaneHost {
    /** Any thread: [work] runs inside the connection, or is told it is gone. */
    fun handToLoop(work: LaneWork)

    /** The way for [work], the lane's one such, into the loop's next pass, so the loop's other connections have theirs first. */
    fun inNextPass(work: LaneWork): NextPass

    /** The loop's pass that runs or ran last: what a turn may spend is counted by it, whoever is inside. */
    fun pass(): Long

    /** Any thread: whether the connection still lives, as a step that runs now finds it. */
    fun place(): StepPlace

    /** Any thread, once the connection ended: [steps] run on a thread of the endpoint's, one at a time. */
    fun afterEnd(steps: Runnable)

    /** The steps held the thread inside for [nanos]. */
    fun stepsTook(nanos: Long)

    /** The clock the steps are timed on. */
    fun nowNanos(): Long

    /** How long the steps of one pass may hold the thread inside, over all its turns; the step that passes it is the pass's last. */
    val turnNanos: Long
}

/**
 * A connection's coroutines that run inside it, as their dispatcher: a step has the connection's streams to itself, with no
 * hand-over, and what it sends leaves in the same turn. Steps run one at a time, in the order they were resumed. A step
 * resumed by another step or by a turn's walk over the streams waits in [own], with no object made; one resumed
 * by any other thread hands the lane to the connection, once. After the connection's end the steps run on [LaneHost.afterEnd].
 *
 * One pass of the loop runs steps for [LaneHost.turnNanos] at most, and no more than [TURN_STEPS], however many turns it makes
 * and whoever hands steps in meanwhile; what is left waits for the next pass, the oldest first. It is not handed to the connection
 * as work, which whoever is inside would do before it leaves.
 *
 * A step must not block: the connection waits for it, and on the loop so does every connection of the loop.
 */
@Queue
internal class InsideLane(
    private val host: LaneHost,
) : CoroutineDispatcher(),
    RunsInside {
    private val claim = AtomicReference(StepsClaim.Idle)

    /** The thread that has the claim, while one has. */
    @Volatile
    private var runner = NO_THREAD

    /** The runner only. */
    private val own = StepRing()
    private val others = WorkInbox<ForeignStep, Nothing>()
    private val toOwn: (ForeignStep) -> Unit = { own.push(it.block, it.context) }
    private val runStep: (Runnable, CoroutineContext) -> Unit = { block, _ -> block.run() }
    private val toOwnStep: (Runnable, CoroutineContext) -> Unit = own::push
    private val owed = QueuedOnce(LaneWork(this, LaneShare.Owed))
    private val left = QueuedOnce(host.inNextPass(LaneWork(this, LaneShare.Left)))

    /** The runner only: what waits for the next pass by its own wish ([nextPass]). */
    private val later = StepRing()

    /** The runner only. */
    private var spent = TurnSpent.No

    /** The runner only: the pass counted, how long its steps ran, and how many they were. */
    private var pass = 0L
    private var used = 0L
    private var ran = 0
    private val overdue = Runnable { runAfterEnd() }

    override fun dispatch(
        context: CoroutineContext,
        block: Runnable,
    ) {
        if (runsHere()) return own.push(block, context)
        others.push(ForeignStep(block, context))
        owe()
    }

    /** Whether the calling thread runs this lane's steps now: only then may it use the connection's streams. */
    fun runsHere(): Boolean = runner == currentThreadId()

    /** A step only: what it finds of its connection. Any other caller has no place here. */
    fun place(): StepPlace {
        if (!runsHere()) raise(Raised.OutsideConnection, QuicCloseCircumstance.Ended)
        return host.place()
    }

    // While the connection lives only the thread inside comes here, so nobody else can have the claim. What this thread handed in
    // from outside goes before what it resumes from here on.
    override fun gather() {
        claim.store(StepsClaim.Running)
        runner = currentThreadId()
        if (!others.looksEmpty()) others.drain(toOwn)
    }

    override fun run() {
        runSteps()
        letGo()
    }

    /** Inside: the pass whose room a stream's gives are counted by. */
    fun passNow(): Long = host.pass()

    /** The runner only: [step] runs with the lane's steps in the loop's next pass, after those left of this one. */
    fun nextPass(step: Runnable) {
        later.push(step, EmptyCoroutineContext)
        left.hand { it.submit() }
    }

    /** The clock is read once a step, after it, so one step costs two readings and each more costs one. */
    private fun runSteps() {
        if (spent == TurnSpent.Yes || !hasSteps()) return
        val pass = host.pass()
        if (pass != this.pass) count(pass)
        val before = used
        var last = host.nowNanos()
        while (ran < TURN_STEPS && used < host.turnNanos) {
            if (!others.looksEmpty()) others.drain(toOwn)
            if (!own.takeInto(runStep)) break
            ran++
            val now = host.nowNanos()
            used += now - last
            last = now
        }
        if (used != before) host.stepsTook(used)
        if (hasSteps()) spent = TurnSpent.Yes
    }

    private fun count(pass: Long) {
        this.pass = pass
        used = 0L
        ran = 0
    }

    /**
     * A step queued before the claim went idle is seen by the look after it; one queued after finds the claim idle. A spent
     * lane stays owed: a step queued meanwhile runs with the ones left.
     */
    private fun letGo() {
        runner = NO_THREAD
        when (spent) {
            TurnSpent.Yes -> {
                claim.store(StepsClaim.Owed)
                left.hand { it.submit() }
            }
            TurnSpent.No -> {
                claim.store(StepsClaim.Idle)
                if (hasSteps()) owe()
            }
        }
    }

    private fun hasSteps(): Boolean = own.size() > 0 || !others.looksEmpty()

    private fun owe() {
        if (claim.compareAndSet(StepsClaim.Idle, StepsClaim.Owed)) owed.hand(host::handToLoop)
    }

    /** After the connection's end, where a runner may be another thread: it looks again once it let go. */
    private fun runAfterEnd() {
        while (true) {
            when (val now = claim.load()) {
                StepsClaim.Running -> return
                StepsClaim.Idle, StepsClaim.Owed ->
                    if (claim.compareAndSet(now, StepsClaim.Running)) {
                        runner = currentThreadId()
                        spent = TurnSpent.No
                        // No loop waits for these steps any more, and its passes may be over.
                        count(pass)
                        while (later.takeInto(toOwnStep)) Unit
                        return run()
                    }
            }
        }
    }

    /** Inside, not in the walk over the streams: [resume] resumes steps, which run at once with the ones queued. */
    inline fun turn(resume: () -> Unit) {
        gather()
        resume()
        runSteps()
        letGo()
    }

    /** Inside: the connection runs the work the lane handed it for [which]. */
    fun inTurn(which: LaneShare) =
        when (which) {
            LaneShare.Owed -> {
                owed.running()
                turn {}
            }
            LaneShare.Left -> {
                left.running()
                turn {
                    spent = TurnSpent.No
                    while (later.takeInto(toOwnStep)) Unit
                }
            }
        }

    /** The connection ended with that work not run. */
    fun gone(which: LaneShare) {
        when (which) {
            LaneShare.Owed -> owed.running()
            LaneShare.Left -> left.running()
        }
        host.afterEnd(overdue)
    }

    override fun toString(): String = "InsideLane"

    companion object {
        /** The most steps of one pass, on a clock too coarse to end it. */
        const val TURN_STEPS = 256
        private const val NO_THREAD = 0L
    }
}

/** [this] connection as its lane's host. */
internal class ConnectionLane(
    private val connection: CoreConnection,
) : LaneHost {
    override val turnNanos: Long get() = connection.decodePolicy.turnBudgetNanos

    override fun handToLoop(work: LaneWork) = connection.handToLoop(work)

    override fun inNextPass(work: LaneWork): NextPass = connection.conn.nextPassOf(work)

    override fun pass(): Long = connection.conn.pass()

    override fun place(): StepPlace =
        when (connection.end()) {
            is EdgeEnd.Open -> StepPlace.Inside
            is EdgeEnd.Ended -> StepPlace.AfterEnd
        }

    override fun afterEnd(steps: Runnable) = connection.handlers.dispatcher().dispatch(HandlerSite.Unnamed, steps)

    override fun nowNanos(): Long = connection.conn.liveNanos()

    /** As a receiver's call on the loop: steps that held the thread past the loop's turn are counted and kept as evidence. */
    override fun stepsTook(nanos: Long) {
        if (nanos <= turnNanos) return
        val session = connection.overranOnLoop()
        when (FlightEvidence.current()) {
            is Evidence.Off -> Unit
            is Evidence.Keeping ->
                FlightEvidence.add(
                    BlockedLoop("the thread inside the connection", session, "the steps of its stream links", nanos.nanoseconds),
                )
        }
    }
}
