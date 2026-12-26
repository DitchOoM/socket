package com.ditchoom.io.loop.edge

import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.loop.Began
import com.ditchoom.io.loop.ChannelLoop
import com.ditchoom.io.loop.ChannelSeat
import com.ditchoom.io.loop.Interest
import com.ditchoom.io.loop.LoopStopped
import com.ditchoom.io.loop.LoopTask
import com.ditchoom.io.loop.OffThePoller
import com.ditchoom.io.loop.Ops
import com.ditchoom.io.loop.Readiness
import com.ditchoom.io.loop.ReadinessWait
import com.ditchoom.io.loop.Reports
import com.ditchoom.io.loop.SeatKey
import com.ditchoom.io.loop.SeatStanding
import com.ditchoom.io.loop.SocketRef
import com.ditchoom.io.loop.StopNotice
import com.ditchoom.io.loop.WaitState
import com.ditchoom.io.loop.resumeOffThisThread
import kotlinx.coroutines.CancellableContinuation
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlin.concurrent.Volatile
import kotlin.concurrent.atomics.AtomicReference

/** A second wait began on a side while one already waited: each side has one waiter at a time. */
internal class ConcurrentWait : IllegalStateException()

/** A seat's key on its loop. Loop thread only. */
private sealed interface Key {
    data object Unregistered : Key

    class Registered(
        val key: SeatKey,
    ) : Key

    data object Detached : Key
}

/** What a seat task does on the loop. */
private enum class Job { ArmIncoming, ArmWrite, Detach, Sweep }

/**
 * A channel's place on a [ChannelLoop] for callers that do their own I/O: the caller reads, accepts or writes on its
 * own thread, and only when the channel has nothing incoming or no room does it wait here, for the loop to see the
 * channel ready. The loop owns the key and its interest; each side asks for interest with a reused task, queued at most
 * once (see [ReadinessWait]). [onLoopStopped] is told once when the loop dies under the channel, before any wait ends Closed.
 */
@InternalIoApi
class ReadinessSeat(
    private val socket: SocketRef,
    /** What the incoming side waits for: [Ops.ACCEPT] on a listener, [Ops.READ] otherwise. */
    private val incomingOp: Int,
    private val loop: ChannelLoop,
    /**
     * Once: the loop does not watch the socket any more, or never did, as the proof says: a descriptor may be closed from here on. On the loop's
     * thread; once the loop stopped, on any.
     */
    private val offTheLoop: (OffThePoller) -> Unit = {},
    private val onLoopStopped: (LoopStopped) -> Unit,
) : ChannelSeat {
    private var key: Key = Key.Unregistered
    private var interest = 0

    /**
     * How the system answered this seat, for a caller whose wait ended [Readiness.Refused]: [SeatStanding.Refused] says why it is not
     * watched. Written on the loop before that wait ends.
     */
    @Volatile
    var standing: SeatStanding = SeatStanding.Seated
        private set

    private val reads = ReadinessWait(::wake)
    private val writes = ReadinessWait(::wake)
    private val stop = StopNotice(onLoopStopped, reads, writes)
    private val tasks = Job.entries.map { SeatTask(it) }

    private fun submit(job: Job) = loop.submit(tasks[job.ordinal])

    /** Waits until the channel may be readable (or, a listener, may accept), or is closed. */
    suspend fun awaitIncoming(): Readiness = await(reads, Job.ArmIncoming)

    /** Waits until the channel may take a write, or is closed. A timeout around it is a cancel. */
    suspend fun awaitWritable(): Readiness = await(writes, Job.ArmWrite)

    private suspend fun await(
        side: ReadinessWait<CancellableContinuation<Readiness>>,
        arm: Job,
    ): Readiness =
        try {
            suspendCancellableCoroutine { cont ->
                when (side.begin(cont)) {
                    Began.MustArm -> submit(arm)
                    Began.Armed -> Unit
                    Began.Shut -> cont.resumeWith(Result.success(Readiness.Closed))
                    Began.Busy -> cont.resumeWith(Result.failure(ConcurrentWait()))
                }
            }
        } catch (cancelled: CancellationException) {
            // Given up here, on the caller's thread, not in a cancellation handler: a continuation with a handler
            // allocates a wrapper on every resume, on the loop. A cancelled waiter the loop wakes meanwhile is a no-op,
            // and only this caller waits on this side, so a waiter still waiting here is this one.
            val now = side.now
            if (now is WaitState.Waiting && now.waiter.isCancelled) side.abandon(now.waiter)
            throw cancelled
        }

    /** Any thread, once (the channel's close guards it): waits end Closed and the loop lets go of the key. */
    fun close() {
        reads.shut()
        writes.shut()
        submit(Job.Detach)
    }

    /**
     * Any thread, after the channel's own close returned (and after [close]): wakes the loop to select once more.
     *
     * The JDK drops a cancelled key at the start of the next select (`SelectorImpl.processDeregisterQueue`,
     * run by `EPollSelectorImpl.doSelect` before and after it blocks) and frees the descriptor of a closed channel only
     * then, but a cancel from another thread does not wake a select in progress. `AbstractSelectionKey.cancel` marks the
     * key invalid first and queues it for the selector second, so [close]'s cancel on the loop can find the key already
     * invalid (the closing thread is between the two steps), queue nothing, and let the loop block before the closing
     * thread's queueing lands. Nothing then wakes the loop, and the key and the descriptor stay held. This runs after
     * the closing thread's queueing is complete, so the pass it causes selects, and drops the key.
     */
    fun channelClosed() = submit(Job.Sweep)

    /** [channelClosed], and [freed] on the loop once that select is over: the descriptor is closed, so its port can be bound again. */
    fun channelClosed(freed: () -> Unit) = loop.submit(SweepThen(freed))

    override fun ready(ops: Int) {
        if (ops and incomingOp != 0) told(incomingOp, reads)
        if (ops and Ops.WRITE != 0) told(Ops.WRITE, writes)
    }

    private fun told(
        op: Int,
        side: ReadinessWait<*>,
    ) {
        when (reports()) {
            Reports.OnArrival -> if (side.arrived() == Interest.Drop) drop(op)
            // Dropped before the waiter is told: while it is ready it would be told again at every pass.
            Reports.WhileReady -> {
                drop(op)
                side.ready()
            }
        }
    }

    private fun reports(): Reports =
        when (val k = key) {
            is Key.Registered -> k.key.reports
            Key.Unregistered, Key.Detached -> Reports.WhileReady
        }

    /** Called once per seat task still queued, and once by the loop: the owner hears it once, before any wait ends. */
    override fun loopStopped(end: LoopStopped) {
        detach()
        stop.stopped(end)
    }

    private fun want(op: Int) {
        interest = interest or op
        apply()
    }

    private fun drop(op: Int) {
        interest = interest and op.inv()
        apply()
    }

    private fun apply() {
        try {
            when (val k = key) {
                Key.Unregistered -> {
                    val made = loop.attach(socket, interest, this)
                    key = Key.Registered(made)
                    stands(made)
                }
                is Key.Registered -> {
                    if (k.key.standing() == SeatStanding.Seated && k.key.interest != interest) k.key.interest = interest
                    stands(k.key)
                }
                Key.Detached -> Unit
            }
        } catch (_: Exception) {
            closedUnderTheLoop()
        }
    }

    private fun stands(on: SeatKey) {
        when (val now = on.standing()) {
            SeatStanding.Seated -> Unit
            SeatStanding.Gone -> closedUnderTheLoop()
            is SeatStanding.Refused -> refused(on, now)
        }
    }

    /**
     * The system does not watch the channel (no memory, the user's limit of watches): every wait is told, and the seat is as before its first
     * one, so the next wait asks again. A shortage passes, and a seat that gave up would leave its caller asking the channel for ever.
     */
    private fun refused(
        on: SeatKey,
        why: SeatStanding.Refused,
    ) {
        standing = why
        loop.detach(on)
        key = Key.Unregistered
        interest = 0
        reads.refused()
        writes.refused()
    }

    /** The channel (or its key with it) closed without [close]: nothing will be ready again, so every wait ends. */
    private fun closedUnderTheLoop() {
        standing = SeatStanding.Gone
        reads.shut()
        writes.shut()
        detach()
    }

    private enum class Watched { Maybe, NoMore }

    /** Whether [offTheLoop] was told. A stopped loop hands its tasks back on whichever threads bring them, several at once. */
    private val watched = AtomicReference(Watched.Maybe)

    private fun detach() {
        val last = key
        key = Key.Detached
        val proof =
            when (last) {
                is Key.Registered -> loop.detach(last.key)
                Key.Unregistered -> loop.neverSeated()
                Key.Detached -> return
            }
        if (watched.compareAndSet(Watched.Maybe, Watched.NoMore)) offTheLoop(proof)
    }

    private fun run(job: Job) {
        when (job) {
            Job.ArmIncoming -> want(incomingOp)
            Job.ArmWrite -> want(Ops.WRITE)
            Job.Detach -> detach()
            // Nothing to do: the loop's select after this task is the work.
            Job.Sweep -> Unit
        }
    }

    private inner class SeatTask(
        private val job: Job,
    ) : LoopTask() {
        override fun run(loop: ChannelLoop) = this@ReadinessSeat.run(job)

        override fun gone(end: LoopStopped) = loopStopped(end)
    }

    /** Runs before a select, and has [freed] run after it: work submitted while a pass runs its work is the next pass's. */
    private class SweepThen(
        private val freed: () -> Unit,
    ) : LoopTask() {
        override fun run(loop: ChannelLoop) = loop.submit(Freed(freed))

        override fun gone(end: LoopStopped) = freed()
    }

    private class Freed(
        private val freed: () -> Unit,
    ) : LoopTask() {
        override fun run(loop: ChannelLoop) = freed()

        /** The loop ends: its selector closes, and every descriptor it held with it. */
        override fun gone(end: LoopStopped) = freed()
    }

    private companion object {
        /** Resumed off the loop thread: a waiter's code never runs on the loop. */
        fun wake(
            waiter: CancellableContinuation<Readiness>,
            readiness: Readiness,
        ) = waiter.resumeOffThisThread(Result.success(readiness))
    }
}
