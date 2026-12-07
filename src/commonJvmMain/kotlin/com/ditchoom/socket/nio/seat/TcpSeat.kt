@file:OptIn(InternalSocketLoopApi::class)

package com.ditchoom.socket.nio.seat

import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.socket.SocketClosedException
import com.ditchoom.socket.io.PackingWriter
import com.ditchoom.socket.io.WriterResume
import com.ditchoom.socket.loop.ChannelLoop
import com.ditchoom.socket.loop.ChannelLoopGroup
import com.ditchoom.socket.loop.ChannelSeat
import com.ditchoom.socket.loop.InternalSocketLoopApi
import com.ditchoom.socket.loop.LoopStopped
import com.ditchoom.socket.loop.LoopTask
import com.ditchoom.socket.loop.resumeOffThisThread
import com.ditchoom.socket.nio.util.blockingClose
import com.ditchoom.socket.wrapJvmException
import kotlinx.coroutines.CancellableContinuation
import kotlinx.coroutines.suspendCancellableCoroutine
import java.io.IOException
import java.net.SocketAddress
import java.nio.channels.SelectionKey
import java.nio.channels.SocketChannel
import java.util.concurrent.atomic.AtomicReference
import kotlin.time.Duration

/** A seat's key on its loop. Loop thread only. */
private sealed interface Key {
    data object Unregistered : Key

    class Registered(
        val key: SelectionKey,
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
private enum class Job { ArmRead, ArmWrite, ArmConnect, Gather, Detach }

/**
 * One non-blocking TCP channel seated on a [ChannelLoop]: reads ([reader]) and writes ([writer]) run on the caller's
 * thread while the channel can take them, and wait on the loop when it cannot. The loop owns the key and its
 * interest; a seat asks for interest with a task, and each task is in the loop's inbox at most once, because only
 * the owner of that side (the one reader, the writer's queue owner, the one connect, the one close) submits it.
 */
internal class TcpSeat(
    val channel: SocketChannel,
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

    private val readDeadline = SeatReadDeadline(loop) { due, stall -> reader.expire(due, stall) }

    val reader: SeatReader = SeatReader({ channel.read(it) }, chunks, { submit(Job.ArmRead) }, deadlines = readDeadline)

    private val gathers =
        SeatGathers(
            ChannelWritev(channel),
            Sides(),
            coalescing = WriteCoalescing.platformDefault,
            clock = loop.clock,
            start = SendCost.platformStart,
        )

    /** Every write on the channel: inline while it is free, packed while one is in flight (see [SeatGathers]). */
    val writer = PackingWriter(gathers, resumeWrite).also { gathers.writer = it }

    private val tasks = Job.entries.map { SeatTask(it) }

    private fun submit(job: Job) = loop.submit(tasks[job.ordinal])

    /** Connects to [address]; a connect the kernel cannot finish at once waits for the loop. */
    suspend fun connect(address: SocketAddress) {
        if (channel.connect(address)) return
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

    override fun ready(ops: Int) {
        try {
            if (ops and SelectionKey.OP_CONNECT != 0) finishConnect()
            if (ops and SelectionKey.OP_READ != 0 && !reader.readable()) drop(SelectionKey.OP_READ)
            if (ops and SelectionKey.OP_WRITE != 0) {
                drop(SelectionKey.OP_WRITE)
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
            } catch (e: IOException) {
                // A failed connect closed the channel, and with it the key: nothing is left to drop interest on.
                connecting = Connecting.None
                waiting.caller.resumeOffThisThread(Result.failure(wrapJvmException(e)))
                detach()
                return
            }
        if (!done) return
        connecting = Connecting.None
        drop(SelectionKey.OP_CONNECT)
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
        channel.blockingClose()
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
            Key.Unregistered -> key = Key.Registered(loop.attach(channel, interest, this))
            is Key.Registered ->
                when {
                    // The channel closed under the loop (its key with it): nothing will be ready again.
                    !k.key.isValid -> failAll(closedCause())
                    k.key.interestOps() != interest -> k.key.interestOps(interest)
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
                Job.ArmRead -> want(SelectionKey.OP_READ)
                Job.ArmWrite -> if (key is Key.Detached) gathers.abandon(closedCause()) else want(SelectionKey.OP_WRITE)
                Job.ArmConnect -> want(SelectionKey.OP_CONNECT)
                Job.Gather -> gathers.resume()
                Job.Detach -> {
                    gathers.abandon(closedCause())
                    detach()
                }
            }
        } catch (e: Exception) {
            failAll(wrapIo(e))
        }
    }

    private fun closedCause(): Throwable =
        when (val now = life.get()) {
            is Life.Closed -> now.cause
            Life.Open -> SocketClosedException.General("Socket is closed.")
        }

    private fun wrapIo(e: Exception): Throwable =
        if (e is IOException) wrapJvmException(e) else SocketClosedException.General("Socket failed on its loop", e)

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
            channel.blockingClose()
        }
    }

    companion object {
        /** The loops every seat of this process runs on, shared with UDP. */
        val loops: ChannelLoopGroup get() = ChannelLoopGroup.shared
    }
}
