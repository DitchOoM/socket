@file:OptIn(InternalSocketLoopApi::class, ExperimentalDatagramApi::class)

package com.ditchoom.socket.udp

import com.ditchoom.buffer.flow.DatagramCloseReason
import com.ditchoom.buffer.flow.ExperimentalDatagramApi
import com.ditchoom.socket.loop.ChannelLoop
import com.ditchoom.socket.loop.ChannelSeat
import com.ditchoom.socket.loop.InternalSocketLoopApi
import com.ditchoom.socket.loop.LoopStopped
import com.ditchoom.socket.loop.LoopTask
import com.ditchoom.socket.loop.resumeOffThisThread
import kotlinx.coroutines.CancellableContinuation
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.suspendCancellableCoroutine
import java.nio.channels.SelectionKey
import java.util.concurrent.atomic.AtomicReference
import java.nio.channels.DatagramChannel as NioChannel

/** How a readiness wait ended. */
internal enum class Readiness {
    /** The channel may take the call it waited for: try it again. */
    Ready,

    /** The channel was closed, or its loop stopped: nothing will be ready again. */
    Closed,
}

/** Who waits on one side (read or write) of a channel. */
internal sealed interface WaitState<out W> {
    /** Nobody waits and no interest is armed for this side. */
    data object Idle : WaitState<Nothing>

    /** [waiter] waits; this side's interest is armed on the loop or its arm task is queued. */
    class Waiting<W>(
        val waiter: W,
    ) : WaitState<W>

    /** The waiter gave up (a timeout, a cancel) with interest armed or its arm queued: the next wait reuses it. */
    data object Abandoned : WaitState<Nothing>

    /** Closed: every wait from now ends [Readiness.Closed]. */
    data object Shut : WaitState<Nothing>
}

/** What [ReadinessWait.begin] did with a waiter. */
internal enum class Began {
    /** From idle: the caller must ask the loop for interest (exactly once). */
    MustArm,

    /** Interest was still armed from an abandoned wait: nothing to ask. */
    Armed,

    /** Closed: the waiter was not taken. */
    Shut,
}

/**
 * One side of a seated channel, lock-free: the caller moves it Idle → Waiting (and asks the loop for interest), the loop
 * moves it Waiting/Abandoned → Idle when the channel is ready (and drops the interest), a cancelled waiter leaves it
 * Abandoned (interest still armed, so the next wait asks for nothing), and a close shuts it. So this side's arm task is
 * queued at most once: only Idle → Waiting queues it, and only the loop, after the task ran, returns the side to Idle.
 */
internal class ReadinessWait<W : Any>(
    private val wake: (W, Readiness) -> Unit,
) {
    private val state = AtomicReference<WaitState<W>>(WaitState.Idle)

    val now: WaitState<W> get() = state.get()

    /** Caller: [waiter] starts waiting. Throws when another waiter already waits on this side. */
    fun begin(waiter: W): Began {
        val waiting = WaitState.Waiting(waiter)
        while (true) {
            when (val seen = state.get()) {
                WaitState.Idle -> if (state.compareAndSet(seen, waiting)) return Began.MustArm
                WaitState.Abandoned -> if (state.compareAndSet(seen, waiting)) return Began.Armed
                WaitState.Shut -> return Began.Shut
                is WaitState.Waiting -> throw ConcurrentDatagramWait()
            }
        }
    }

    /** Any thread: [waiter] gave up. Its interest stays armed for the next wait. */
    fun abandon(waiter: W) {
        val seen = state.get()
        if (seen is WaitState.Waiting && seen.waiter === waiter) state.compareAndSet(seen, WaitState.Abandoned)
    }

    /** Loop: the channel is ready for this side. The side is idle afterwards, and its interest must be dropped. */
    fun ready() {
        while (true) {
            when (val seen = state.get()) {
                is WaitState.Waiting ->
                    if (state.compareAndSet(seen, WaitState.Idle)) {
                        wake(seen.waiter, Readiness.Ready)
                        return
                    }
                WaitState.Abandoned -> if (state.compareAndSet(seen, WaitState.Idle)) return
                WaitState.Idle, WaitState.Shut -> return
            }
        }
    }

    /** Any thread, idempotent: every wait, now and later, ends [Readiness.Closed]. */
    fun shut() {
        val seen = state.getAndSet(WaitState.Shut)
        if (seen is WaitState.Waiting) wake(seen.waiter, Readiness.Closed)
    }
}

/** A second receive (or send) waited while one already waited: the channel is confined to one of each. */
internal class ConcurrentDatagramWait : IllegalStateException("a receive or send already waits on this datagram channel")

/** A seat's key on its loop. Loop thread only. */
private sealed interface Key {
    data object Unregistered : Key

    class Registered(
        val key: SelectionKey,
    ) : Key

    data object Detached : Key
}

/** What a seat task does on the loop. */
private enum class Job { ArmRead, ArmWrite, Detach }

/** The loop the channel was seated on stopped: [cause] is why. Reported as a receive's close reason. */
internal class LoopFailed(
    val cause: Throwable,
) : DatagramCloseReason {
    override fun toString(): String = "LoopFailed($cause)"
}

/**
 * A datagram channel's place on a [ChannelLoop]: the caller sends and receives on its own thread, and only when the
 * socket has nothing to read or no room to send does it wait here, for the loop to see the channel ready. The loop owns
 * the key and its interest; each side asks for interest with a reused task, queued at most once (see [ReadinessWait]).
 * [onLoopStopped] closes the channel when the loop dies under it.
 */
internal class DatagramSeat(
    private val channel: NioChannel,
    private val loop: ChannelLoop,
    private val onLoopStopped: (LoopFailed) -> Unit,
) : ChannelSeat {
    private var key: Key = Key.Unregistered
    private var interest = 0

    private val reads = ReadinessWait(::wake)
    private val writes = ReadinessWait(::wake)
    private val tasks = Job.entries.map { SeatTask(it) }

    private fun submit(job: Job) = loop.submit(tasks[job.ordinal])

    /** Waits until the channel may be readable, or is closed. */
    suspend fun awaitReadable(): Readiness = await(reads, Job.ArmRead)

    /** Waits until the channel may take a datagram, or is closed. A timeout around it is a cancel. */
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

    override fun ready(ops: Int) {
        if (ops and SelectionKey.OP_READ != 0) {
            drop(SelectionKey.OP_READ)
            reads.ready()
        }
        if (ops and SelectionKey.OP_WRITE != 0) {
            drop(SelectionKey.OP_WRITE)
            writes.ready()
        }
    }

    override fun loopStopped(end: LoopStopped) {
        val failed = LoopFailed(end.cause)
        reads.shut()
        writes.shut()
        key = Key.Detached
        onLoopStopped(failed)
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
                Key.Unregistered -> key = Key.Registered(loop.attach(channel, interest, this))
                is Key.Registered -> if (k.key.isValid && k.key.interestOps() != interest) k.key.interestOps(interest)
                Key.Detached -> Unit
            }
        } catch (_: Exception) {
            // Closed under the loop (the channel, or its key with it): nothing will be ready again, so every wait ends.
            reads.shut()
            writes.shut()
            detach()
        }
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
            Job.ArmRead -> want(SelectionKey.OP_READ)
            Job.ArmWrite -> want(SelectionKey.OP_WRITE)
            Job.Detach -> detach()
        }
    }

    private inner class SeatTask(
        private val job: Job,
    ) : LoopTask() {
        override fun run(loop: ChannelLoop) = this@DatagramSeat.run(job)

        override fun gone(end: LoopStopped) = loopStopped(end)
    }

    private companion object {
        /** Resumed off the loop thread: a waiter's code never runs on the loop. */
        fun wake(
            waiter: CancellableContinuation<Readiness>,
            readiness: Readiness,
        ) = waiter.resumeOffThisThread(Result.success(readiness))
    }
}
