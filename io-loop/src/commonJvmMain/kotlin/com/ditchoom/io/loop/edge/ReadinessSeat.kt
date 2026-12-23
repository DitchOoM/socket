package com.ditchoom.io.loop.edge

import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.loop.Began
import com.ditchoom.io.loop.ChannelLoop
import com.ditchoom.io.loop.ChannelSeat
import com.ditchoom.io.loop.LoopStopped
import com.ditchoom.io.loop.LoopTask
import com.ditchoom.io.loop.Readiness
import com.ditchoom.io.loop.ReadinessWait
import com.ditchoom.io.loop.SeatKey
import com.ditchoom.io.loop.SocketRef
import com.ditchoom.io.loop.StopNotice
import com.ditchoom.io.loop.WaitState
import com.ditchoom.io.loop.resumeOffThisThread
import kotlinx.coroutines.CancellableContinuation
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.suspendCancellableCoroutine
import java.nio.channels.SelectableChannel
import java.nio.channels.SelectionKey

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
 * once (see [ReadinessWait]). [onLoopStopped] is told once when the loop dies under the channel, before any wait ends Closed. The incoming side waits for `OP_ACCEPT` on a listener and `OP_READ` otherwise.
 */
@InternalIoApi
class ReadinessSeat(
    private val channel: SelectableChannel,
    private val loop: ChannelLoop,
    private val onLoopStopped: (LoopStopped) -> Unit,
) : ChannelSeat {
    private val incomingOp = channel.validOps() and (SelectionKey.OP_ACCEPT or SelectionKey.OP_READ)

    private val socket = SocketRef(channel)
    private var key: Key = Key.Unregistered
    private var interest = 0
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
     * The JDK drops a cancelled key at the start of the next select ([sun.nio.ch.SelectorImpl.processDeregisterQueue],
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
        if (ops and incomingOp != 0) {
            drop(incomingOp)
            reads.ready()
        }
        if (ops and SelectionKey.OP_WRITE != 0) {
            drop(SelectionKey.OP_WRITE)
            writes.ready()
        }
    }

    /** Called once per seat task still queued, and once by the loop: the owner hears it once, before any wait ends. */
    override fun loopStopped(end: LoopStopped) {
        key = Key.Detached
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
                Key.Unregistered -> key = Key.Registered(loop.attach(socket, interest, this))
                is Key.Registered ->
                    when {
                        !k.key.isValid() -> closedUnderTheLoop()
                        k.key.interest != interest -> k.key.interest = interest
                    }
                Key.Detached -> Unit
            }
        } catch (_: Exception) {
            closedUnderTheLoop()
        }
    }

    /** The channel (or its key with it) closed without [close]: nothing will be ready again, so every wait ends. */
    private fun closedUnderTheLoop() {
        reads.shut()
        writes.shut()
        detach()
    }

    private fun detach() {
        when (val k = key) {
            is Key.Registered -> loop.detach(k.key)
            Key.Unregistered, Key.Detached -> Unit
        }
        key = Key.Detached
    }

    private fun run(job: Job) {
        when (job) {
            Job.ArmIncoming -> want(incomingOp)
            Job.ArmWrite -> want(SelectionKey.OP_WRITE)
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
