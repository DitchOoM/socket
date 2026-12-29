@file:OptIn(ExperimentalAtomicApi::class)

package com.ditchoom.quic.quiche.core.sched

import com.ditchoom.io.loop.InboxItem
import com.ditchoom.io.loop.Queue
import com.ditchoom.io.loop.WorkInbox
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Runnable
import kotlin.concurrent.Volatile
import kotlin.concurrent.atomics.AtomicInt
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.concurrent.atomics.decrementAndFetch
import kotlin.concurrent.atomics.incrementAndFetch
import kotlin.coroutines.CoroutineContext

/** Who holds a lane. Only the holder runs its steps, so a lane's steps never run at the same time. */
internal sealed interface LaneClaim {
    /** Nobody. Whoever queues a step next claims it, after the step is queued. */
    data object Idle : LaneClaim

    /** A ready queue: exactly one queue has it, or the thread that claimed it is putting it in one. */
    data object Ready : LaneClaim

    /** [worker] runs its steps. Each worker has one, made with it. */
    class Held(
        val worker: PoolWorker,
    ) : LaneClaim
}

/** What [HandlerLane.release] did. */
internal enum class Release {
    /** The lane is idle: whoever queues its next step claims it. */
    Released,

    /** A step arrived as the holder let go, and the holder took the lane back: it runs that step too. */
    Reclaimed,
}

/** A step queued from a thread that is neither the lane's loop in a pass nor its holder. Allocated per such step. */
internal class ForeignStep(
    val block: Runnable,
    val context: CoroutineContext,
) : InboxItem<ForeignStep>() {
    override fun self(): ForeignStep = this
}

/** A lane's place in its pool's any-thread queue of ready lanes; one per lane, in that queue only while ready. */
internal class ReadyLink(
    val lane: HandlerLane,
) : InboxItem<ReadyLink>() {
    override fun self(): ReadyLink = this
}

/**
 * One connection's handler coroutines, as a dispatcher whose steps only its holder runs. A step resumed by the
 * connection's loop in a pass is a slot in [fromLoop], made ready to the pool once at the end of the pass; one resumed
 * by the holder joins [fromHolder]; any other is a node in [fromOthers] and makes the lane ready at once. A step is
 * always queued before the lane is claimed, and the holder looks for steps again after it lets go, so a step is never
 * left with nobody to run it.
 */
@Queue
internal class HandlerLane(
    private val pool: HandlerPool,
    private val feed: LoopFeed,
    /** The connection whose handlers run here, as reports name it. */
    val connection: LaneName,
) : CoroutineDispatcher(),
    ReadyTake {
    private val claim = AtomicReference<LaneClaim>(LaneClaim.Idle)

    /** What the connection's observer is told of this lane's steps: [StepWatch.Off] until its seat is observed. */
    @Volatile
    var steps: StepWatch = StepWatch.Off
        private set

    /** Any thread, once its seat is observed: this lane's steps are told to [steps]. A lane is never unobserved. */
    fun watchedBy(steps: StepWatch) {
        if (steps !== StepWatch.Off) this.steps = steps
    }

    private val fromLoop = StepRing()
    private val fromHolder = StepRing()
    private val fromOthers = WorkInbox<ForeignStep, Nothing>()

    /** Steps in [fromOthers], which a stack cannot count by itself. */
    private val othersQueued = AtomicInt(0)
    val link = ReadyLink(this)

    /** Loop thread only: the pass of the feed's outbox in which a step last joined [fromLoop]. */
    private var touchedIn = 0L
    private val toHolder: (ForeignStep) -> Unit = {
        othersQueued.decrementAndFetch().let { }
        fromHolder.push(it.block, it.context)
    }

    override fun dispatch(
        context: CoroutineContext,
        block: Runnable,
    ) {
        val outbox = feed.outbox
        if (outbox.inPassHere()) {
            fromLoop.push(block, context)
            if (touchedIn != outbox.pass()) {
                touchedIn = outbox.pass()
                outbox.touched(this)
            }
        } else if (heldHere()) {
            fromHolder.push(block, context)
        } else {
            othersQueued.incrementAndFetch().let { }
            fromOthers.push(ForeignStep(block, context))
            if (claim.compareAndSet(LaneClaim.Idle, LaneClaim.Ready)) pool.placeFromAnywhere(this)
        }
    }

    /** The loop thread, at the end of a pass in which a step joined [fromLoop]: an idle lane becomes ready. */
    fun readyFromLoop() {
        if (claim.compareAndSet(LaneClaim.Idle, LaneClaim.Ready)) feed.readied(this)
    }

    /** The worker that took this lane from a ready queue now holds it. */
    fun hold(worker: PoolWorker) = claim.store(worker.held)

    /** The holder, giving the lane back to the ready queues with its steps still queued. */
    fun unhold() = claim.store(LaneClaim.Ready)

    /**
     * The holder: runs up to [budget] steps through [run], each source's oldest in turn, so steps that keep resuming their
     * own lane hold up none from elsewhere; returns how many ran.
     */
    fun runSteps(
        run: (Runnable, CoroutineContext) -> Unit,
        budget: Int,
    ): Int {
        var ran = 0
        while (ran < budget) {
            val before = ran
            if (fromHolder.takeInto(run)) ran++
            if (ran < budget && fromLoop.takeInto(run)) ran++
            if (!fromOthers.looksEmpty()) {
                fromOthers.drain(toHolder)
            } else if (ran == before) {
                return ran
            }
        }
        return ran
    }

    /** The holder: whether a step waits in any source. */
    fun hasSteps(): Boolean = fromHolder.size() > 0 || fromLoop.size() > 0 || !fromOthers.looksEmpty()

    /**
     * The holder, with no step left: lets go, then looks again. A step queued before the claim went idle is seen by that
     * look; one queued after is claimed by its own producer. Only one of the two compare-and-sets can win.
     */
    fun release(worker: PoolWorker): Release {
        claim.store(LaneClaim.Idle)
        return if (hasSteps() && claim.compareAndSet(LaneClaim.Idle, worker.held)) Release.Reclaimed else Release.Released
    }

    /** Any thread: steps queued and not yet run, from every source, at the moment of reading. */
    fun pending(): Int = fromLoop.size() + fromHolder.size() + othersQueued.load()

    /** Any thread: who holds the lane now. */
    fun claimNow(): LaneClaim = claim.load()

    /** A step of this lane: it runs code of [site] from here, as reports name it. */
    fun stepTurnsTo(site: HandlerSite) {
        when (val now = claim.load()) {
            is LaneClaim.Held -> now.worker.stepTurnsTo(site)
            is LaneClaim.Idle, is LaneClaim.Ready -> Unit
        }
    }

    /**
     * As [stepTurnsTo], answering with what [timed] makes of the time the turn was read at, on the loop's clock (no new
     * reading: the one the turn made), or with [untimed] when the lane runs no timed step.
     */
    inline fun <R> stepTurnsTo(
        site: HandlerSite,
        timed: (at: Long) -> R,
        untimed: () -> R,
    ): R =
        when (val now = claimNow()) {
            is LaneClaim.Held -> {
                now.worker.stepTurnsTo(site)
                timed(now.worker.stepBegan())
            }
            is LaneClaim.Idle, is LaneClaim.Ready -> untimed()
        }

    /** As [stepTurnsTo], answering how long the part of the step before took. */
    fun timedTurnTo(site: HandlerSite): Long =
        when (val now = claim.load()) {
            is LaneClaim.Held -> now.worker.stepTurnsTo(site)
            is LaneClaim.Idle, is LaneClaim.Ready -> 0L
        }

    private fun heldHere(): Boolean =
        when (val now = claim.load()) {
            is LaneClaim.Held -> now.worker.onThisThread()
            is LaneClaim.Idle, is LaneClaim.Ready -> false
        }

    /** Any thread, for a failure's text: who holds the lane, and the steps queued in each source. */
    fun described(): String {
        val owner =
            when (claim.load()) {
                is LaneClaim.Idle -> "nobody"
                is LaneClaim.Ready -> "a ready queue"
                is LaneClaim.Held -> "a worker"
            }
        return "owner=$owner fromLoop=${fromLoop.size()} fromHolder=${fromHolder.size()} fromOthers=${othersQueued.load()}"
    }

    override fun toString(): String = "HandlerLane($connection)"
}
