@file:OptIn(InternalSocketLoopApi::class, ExperimentalAtomicApi::class)

package com.ditchoom.tcp.internal.seat

import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.transport.PlatformIOException
import com.ditchoom.transport.SocketClosedException
import com.ditchoom.transport.io.PackingWriter
import com.ditchoom.transport.io.WriterResume
import com.ditchoom.transport.loop.ChannelLoop
import com.ditchoom.transport.loop.ChannelLoopGroup
import com.ditchoom.transport.loop.ChannelSeat
import com.ditchoom.transport.loop.InternalSocketLoopApi
import com.ditchoom.transport.loop.LoopStopped
import com.ditchoom.transport.loop.LoopTask
import com.ditchoom.transport.loop.Ops
import com.ditchoom.transport.loop.SeatKey
import com.ditchoom.transport.loop.resumeOffThisThread
import kotlinx.coroutines.CancellableContinuation
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlin.concurrent.atomics.AtomicInt
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.time.Duration

/** A seat's key on its loop. Loop thread only. */
private sealed interface Key {
    data object Unregistered : Key

    class Registered(
        val key: SeatKey,
    ) : Key

    data object Detached : Key
}

/** A connect waiting for the loop to see it finish. */
private sealed interface Connecting {
    data object None : Connecting

    class Waiting(
        val caller: CancellableContinuation<Unit>,
    ) : Connecting
}

/** Whether a seat was closed, and why. */
private sealed interface Life {
    data object Open : Life

    class Closed(
        val cause: Throwable,
    ) : Life
}

/** What a seat task does on the loop. */
private enum class Job { ArmRead, ArmWrite, ArmConnect, Gather, Detach, Abort }

/**
 * One non-blocking TCP socket seated on a [ChannelLoop]: reads ([reader]) and writes ([writer]) run on the caller's
 * thread while the channel can take them, and wait on the loop when it cannot. The loop owns the key and its
 * interest; a seat asks for interest with a task, and each task is in the loop's inbox at most once, because only
 * the owner of that side (the one reader, the writer's queue owner, the one connect, the one close) submits it.
 */
internal class TcpSeat(
    val channel: SeatChannel,
    val loop: ChannelLoop,
    /** Where the seat's reads take their buffers, and where a buffer the seat is done with goes back. */
    val chunks: ChunkSource,
) : ChannelSeat {
    /**
     * Resumes a caller whose write finished. On the loop: hand the caller back through its dispatcher. On a caller's
     * thread: resume as it stands, so a write that completed inline returns without a dispatch.
     */
    internal val resumeWrite =
        WriterResume {
            cont,
            result,
            ->
            if (loop.onLoop) cont.resumeOffThisThread(result) else cont.resumeWith(result)
        }

    private var key: Key = Key.Unregistered
    private var interest = 0
    private var connecting: Connecting = Connecting.None
    private val life = AtomicReference<Life>(Life.Open)

    /** 1 once an abort was asked for: read by no operation, only by the command it queued. */
    private val aborts = AtomicInt(0)

    private val readDeadline = SeatReadDeadline(loop) { due, stall -> reader.expire(due, stall) }

    val reader: SeatReader = SeatReader(channel, chunks, { submit(Job.ArmRead) }, deadlines = readDeadline)

    private val gathers =
        SeatGathers(
            channel,
            Sides(),
            coalescing = WriteCoalescing.platformDefault,
            clock = loop.clock,
            start = SendCost.platformStart,
        )

    /** Every write on the channel: inline while it is free, packed while one is in flight (see [SeatGathers]). */
    val writer = PackingWriter(gathers, resumeWrite).also { gathers.writer = it }

    private val tasks = Job.entries.map { SeatTask(it) }

    private fun submit(job: Job) = loop.submit(tasks[job.ordinal])

    /** Starts a connect with [start]; one the kernel cannot finish at once waits for the loop. */
    suspend fun connect(start: ConnectStart) {
        if (start.start()) return
        suspendCancellableCoroutine { cont ->
            connecting = Connecting.Waiting(cont)
            submit(Job.ArmConnect)
        }
    }

    /** Reads bytes (never empty) within [timeout]; throws [eof] at the end of the stream, [ReadDeadlineExpired] when time ran out. */
    suspend fun read(
        timeout: Duration,
        eof: () -> Throwable,
    ): PlatformBuffer = reader.read(timeout, eof)

    /** Any thread, once: reads and writes still waiting fail, and the loop lets go of the channel. */
    fun close(cause: Throwable = SocketClosedException.General("Socket is closed.")) {
        if (!life.compareAndSet(Life.Open, Life.Closed(cause))) return
        reader.fail(cause)
        writer.close(cause)
        submit(Job.Detach)
    }

    /**
     * Any thread, once: what [close] does, and the loop then resets the connection (dropping what is unsent) in place of a
     * graceful close. The seat reads nothing and writes nothing more on the caller's account: only the command it queues.
     */
    fun abort(cause: Throwable = SocketClosedException.General("Socket is closed.")) {
        if (!life.compareAndSet(Life.Open, Life.Closed(cause))) {
            // A close already began and the channel may still be closing gracefully: the reset still goes out.
            if (aborts.compareAndSet(0, 1)) submit(Job.Abort)
            return
        }
        aborts.store(1)
        reader.fail(cause)
        writer.close(cause)
        submit(Job.Abort)
    }

    override fun ready(ops: Int) {
        try {
            if (ops and Ops.CONNECT != 0) finishConnect()
            if (ops and Ops.READ != 0 && !reader.readable()) drop(Ops.READ)
            if (ops and Ops.WRITE != 0) {
                drop(Ops.WRITE)
                gathers.resume()
            }
        } catch (e: Exception) {
            failAll(wrapIo(e))
        }
    }

    override fun loopStopped(end: LoopStopped) = failAll(SocketClosedException.General("The socket's loop stopped", end.cause))

    private fun finishConnect() {
        val waiting = connecting as? Connecting.Waiting ?: return
        val done =
            try {
                channel.finishConnect()
            } catch (e: PlatformIOException) {
                // A failed connect closed the channel, and with it the key: nothing is left to drop interest on.
                connecting = Connecting.None
                waiting.caller.resumeOffThisThread(Result.failure(e))
                detach()
                return
            }
        if (!done) return
        connecting = Connecting.None
        drop(Ops.CONNECT)
        waiting.caller.resumeOffThisThread(Result.success(Unit))
    }

    /** Loop thread: everything waiting on this seat fails with [cause], and the seat leaves the loop. */
    private fun failAll(cause: Throwable) {
        reader.fail(cause)
        gathers.abandon(cause)
        when (val c = connecting) {
            is Connecting.Waiting -> c.caller.resumeOffThisThread(Result.failure(cause))
            Connecting.None -> Unit
        }
        connecting = Connecting.None
        detach()
        channel.closeNow()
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
        when (val k = key) {
            Key.Unregistered -> key = Key.Registered(loop.attach(channel.socket, interest, this))
            is Key.Registered ->
                when {
                    // The channel closed under the loop (its key with it): nothing will be ready again.
                    !k.key.isValid -> failAll(closedCause())
                    k.key.interest != interest -> k.key.interest = interest
                }
            Key.Detached -> Unit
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
        try {
            when (job) {
                Job.ArmRead -> want(Ops.READ)
                Job.ArmWrite -> if (key is Key.Detached) gathers.abandon(closedCause()) else want(Ops.WRITE)
                Job.ArmConnect -> want(Ops.CONNECT)
                Job.Gather -> gathers.resume()
                Job.Detach -> {
                    gathers.abandon(closedCause())
                    detach()
                }
                Job.Abort -> {
                    gathers.abandon(closedCause())
                    detach()
                    channel.abortNow()
                }
            }
        } catch (e: Exception) {
            failAll(wrapIo(e))
        }
    }

    private fun closedCause(): Throwable =
        when (val now = life.load()) {
            is Life.Closed -> now.cause
            Life.Open -> SocketClosedException.General("Socket is closed.")
        }

    private fun wrapIo(e: Exception): Throwable = channel.failureOf(e)

    private inner class SeatTask(
        private val job: Job,
    ) : LoopTask() {
        override fun run(loop: ChannelLoop) = this@TcpSeat.run(job)

        override fun gone(end: LoopStopped) = loopStopped(end)
    }

    private inner class Sides : WriteInterest {
        override val onLoop: Boolean get() = loop.onLoop

        override fun armWrite() = submit(Job.ArmWrite)

        override fun handOff() = submit(Job.Gather)

        /** A writer gave up with its bytes in a gather: the seat closes (so a waiting reader learns it), then the channel. */
        override fun closeLink() {
            close(SocketClosedException.General("A write was cancelled with its bytes in flight: the socket closed"))
            channel.closeNow()
        }
    }

    companion object {
        /** The loops every seat of this process runs on, shared with UDP. */
        val loops: ChannelLoopGroup get() = ChannelLoopGroup.shared
    }
}
