@file:OptIn(ExperimentalAtomicApi::class)

package com.ditchoom.socket.quic.core.sched

import com.ditchoom.socket.quic.core.observe.LoopOnly
import com.ditchoom.socket.quic.core.observe.Queue
import com.ditchoom.socket.quic.currentThreadId
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi

/** Whether a loop is in a pass, and on which thread. */
private sealed interface Pass {
    data object Between : Pass

    class On(
        val thread: Long,
    ) : Pass
}

/**
 * A loop's side of the handler pools: the lanes whose steps its pass queued, made ready together when the pass ends.
 * A step the loop resumes during a pass is a slot write; at the pass's end each lane it touched is claimed once, the
 * lanes of one pool go to that pool's ring for this loop, and each pool wakes at most one parked thread. Between
 * passes the loop's thread is like any other, so a resume then is queued as from any thread.
 */
@Queue
internal class HandlerOutbox(
    /** Any thread: makes the loop run another pass, so a step handed to a lane its own thread runs is not left waiting. */
    private val wake: () -> Unit = {},
) {
    private val loopPoolRef = AtomicReference<LoopPoolSlot>(LoopPoolSlot.Unmade)
    private val pass = AtomicReference<Pass>(Pass.Between)

    /** Every pool this loop feeds, registered from any thread as each first gets a lane here. */
    private val feeds = AtomicReference(emptyArray<LoopFeed>())

    /** Loop thread only, as is every member but [inPassHere]. */
    private var on = Pass.On(Long.MIN_VALUE)
    private var passes = 0L
    private val touched = ArrayList<HandlerLane>()
    private val readied = ArrayList<LoopFeed>()

    /** A pass begins on this thread. */
    fun begin() {
        val thread = currentThreadId()
        if (on.thread != thread) on = Pass.On(thread)
        passes++
        pass.store(on)
    }

    /** Any thread: whether this is the loop's thread, in a pass. */
    fun inPassHere(): Boolean =
        when (val now = pass.load()) {
            is Pass.On -> now.thread == currentThreadId()
            is Pass.Between -> false
        }

    /** The number of the pass under way. */
    fun pass(): Long = passes

    /** [lane] had a step queued in this pass. */
    fun touched(lane: HandlerLane) {
        touched.add(lane)
    }

    /** [feed] had a lane made ready in this pass. */
    fun readied(feed: LoopFeed) {
        readied.add(feed)
    }

    /**
     * The pass ends: every lane it touched is made ready, and each pool that has new ready lanes is told once. Then,
     * out of the pass, a pool its loop's caller runs runs what is ready.
     */
    fun end() {
        for (i in touched.indices) touched[i].readyFromLoop()
        touched.clear()
        for (i in readied.indices) readied[i].passEnded()
        readied.clear()
        pass.store(Pass.Between)
        val fed = feeds.load()
        for (i in fed.indices) fed[i].pool.passEnded()
    }

    /** Any thread: makes the loop run a pass. */
    fun wakeLoop() = wake()

    /** Any thread: whether this is the thread that drives the loop. */
    fun onLoopThread(): Boolean = on.thread == currentThreadId()

    /**
     * Any thread: the pool whose lanes this loop's own thread runs after each pass, made by the first caller under
     * [contain]; a stopped loop's is stopped.
     */
    fun loopPool(contain: (kotlinx.coroutines.Runnable) -> Caught): HandlerPool {
        while (true) {
            when (val now = loopPoolRef.load()) {
                is LoopPoolSlot.Made -> return now.pool
                is LoopPoolSlot.Unmade -> {
                    val made = HandlerPool(HandlerThreads.ByLoopCaller, "loop-lane", contain)
                    if (loopPoolRef.compareAndSet(now, LoopPoolSlot.Made(made))) return made
                }
            }
        }
    }

    /** Loop thread, as it stops: nothing runs this loop's lanes any more, so what waits in them runs off the loop, and so does all that comes. */
    fun stopped() {
        when (val now = loopPoolRef.load()) {
            is LoopPoolSlot.Made -> now.pool.loopStopped()
            is LoopPoolSlot.Unmade -> Unit
        }
    }

    /** Any thread: [feed] feeds a pool from this loop. */
    fun fed(feed: LoopFeed) {
        while (true) {
            val now = feeds.load()
            if (feeds.compareAndSet(now, now + feed)) return
        }
    }
}

/** Whether this loop's own pool is made. */
private sealed interface LoopPoolSlot {
    data object Unmade : LoopPoolSlot

    class Made(
        val pool: HandlerPool,
    ) : LoopPoolSlot
}

/**
 * The ready lanes one loop hands one pool: a ring the loop alone pushes to and the pool's threads take from, so a
 * pass's lanes cost the loop no compare-and-set and no allocation, and the pool one wake.
 */
@LoopOnly
internal class LoopFeed(
    val pool: HandlerPool,
    val outbox: HandlerOutbox,
) {
    val ring = LaneRing()
    private var readiedIn = 0L

    /** The loop thread: [lane] was claimed ready in this pass. */
    fun readied(lane: HandlerLane) {
        ring.push(lane)
        if (readiedIn != outbox.pass()) {
            readiedIn = outbox.pass()
            outbox.readied(this)
        }
    }

    /** The loop thread, once per pass that readied a lane here. */
    fun passEnded() = pool.pushed(ring)
}
