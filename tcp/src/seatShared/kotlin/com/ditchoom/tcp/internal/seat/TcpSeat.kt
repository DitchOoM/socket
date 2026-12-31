@file:OptIn(InternalIoApi::class, ExperimentalAtomicApi::class, InternalSocketApi::class)

package com.ditchoom.tcp.internal.seat

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.managed
import com.ditchoom.io.HeldOver
import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.LateLoop
import com.ditchoom.io.LateLoopSink
import com.ditchoom.io.chunk.PackingWriter
import com.ditchoom.io.chunk.WriteCounting
import com.ditchoom.io.chunk.WriterResume
import com.ditchoom.io.loop.ChannelLoop
import com.ditchoom.io.loop.ChannelLoopGroup
import com.ditchoom.io.loop.ChannelSeat
import com.ditchoom.io.loop.LoopStopped
import com.ditchoom.io.loop.LoopTask
import com.ditchoom.io.loop.Nanos
import com.ditchoom.io.loop.Ops
import com.ditchoom.io.loop.SeatStanding
import com.ditchoom.io.loop.resumeOffThisThread
import com.ditchoom.io.ownWork
import com.ditchoom.tcp.ClaimedSocket
import com.ditchoom.tcp.HandoffAsk
import com.ditchoom.tcp.HandoffJob
import com.ditchoom.tcp.HandoffKind
import com.ditchoom.tcp.HandoffSink
import com.ditchoom.tcp.NoLimitReason
import com.ditchoom.tcp.WhileDialing
import com.ditchoom.transport.ClosedFault
import com.ditchoom.transport.InternalSocketApi
import com.ditchoom.transport.TransportException
import kotlinx.coroutines.Runnable
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlin.concurrent.Volatile
import kotlin.concurrent.atomics.AtomicInt
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.time.Duration

/** What a seat task does on the loop. */
private typealias Job = HandoffJob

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
    /** Who keeps this connection's unsent bytes in the kernel within its limit. */
    val limit: UnsentLimit = UnsentLimit.PlatformKept(NoLimitReason.UnsupportedHost("unspecified")),
    /** The connection's injected memory, for the copy a write goes on from once its caller has its own back. */
    copies: BufferFactory = BufferFactory.managed(),
) : ChannelSeat,
    ClaimedSocket {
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

    /** Who is told, on the loop, that the loop ran late: the connection's reads once it owns the seat, which tell its observer. */
    @Volatile
    var lateTell: LateLoopSink = LateLoopSink.None

    override fun loopLate(report: LateLoop) = lateTell.late(report)

    /**
     * Where the hand-off points of this seat and its loop are told (a connection's reads, when an observer asks for them): the post
     * of each task, its taking, the system's readiness, the claim of a close, a read deadline, a cancelled write, the loop's end.
     */
    @Volatile
    var handoffs: HandoffSink = HandoffSink.None

    /** Tells [kind] to [handoffs], with this thread's name and the loop's pass number; nothing, and nothing read, when no one watches. */
    private fun hand(kind: HandoffKind) {
        val sink = handoffs
        if (sink.ask === HandoffAsk.Wanted) sink.told(kind, loop.port.passesBegun(), ThreadMark.ofCurrent().name)
    }

    private var key: SeatPlace = SeatPlace.Unregistered
    private var interest = 0
    private var connecting: SeatConnect = SeatConnect.None
    private val life = AtomicReference<SeatLife>(SeatLife.Open)

    /** 1 once an abort was asked for: read by no operation, only by the command it queued. */
    private val aborts = AtomicInt(0)

    private val readDeadline =
        SeatReadDeadline(loop) { due, stall ->
            hand(HandoffKind.ReadTimerFired)
            // It looks at the channel, with a buffer of the application's own factory: what fails there ends the seat, as in a turn at the
            // channel, or the read would wait on with no deadline left.
            try {
                reader.expire(due, stall)
            } catch (e: Exception) {
                failAll(wrapIo(e))
            }
        }

    /** How the peer's side ended, told by the first of this seat's reads and writes that learns it. */
    private val ends = StreamEnds { known -> reader.ended(known) }

    /** On the loop: the reader's wake goes with the others of the loop's turn. Elsewhere (a close): at once. */
    private val wake = Wake { reader -> if (loop.onLoop) loop.wake(reader) else Wake.OffThisThread.wake(reader) }

    val reader: SeatReader = SeatReader(channel, chunks, { submit(Job.ArmRead) }, wake, readDeadline, ends)

    private val gathers =
        SeatGathers(
            channel,
            Sides(),
            coalescing = WriteCoalescing.platformDefault,
            clock = loop.clock,
            start = SendCost.platformStart,
            limit = limit,
            ends = ends,
            copies = copies,
        )

    /** Every write on the channel: inline while it is free, packed while one is in flight (see [SeatGathers]). */
    val writer = PackingWriter(gathers, WriteCounting.tally("jvm-seat"), resumeWrite).also { gathers.writer = it }

    /** Loop thread: where the graceful close is (see [finish]), and what to tell once it stopped. */
    private var goodbye = SeatGoodbye.NotAsked
    private var writes = SeatWrites.Going

    private val draining: Boolean get() = goodbye != SeatGoodbye.NotAsked

    /** Whoever waits for the end that [finish] began: told once, by whatever ends the seat, also when its drain never ran. */
    @Volatile
    private var drained: SeatEnd = SeatEnd.NotAsked

    // What an open connection asks for again and again: kept, so that asking allocates nothing.
    private val armRead = SeatTask(Job.ArmRead)
    private val armWrite = SeatTask(Job.ArmWrite)
    private val gather = SeatTask(Job.Gather)
    private val returnKept = SeatTask(Job.ReturnKept)

    /** A job of the connection's start or end is asked for once (its caller won the claim to it), so its task is made then: an idle connection holds none. */
    private fun submit(job: Job) =
        when (job) {
            Job.ArmRead -> armRead
            Job.ArmWrite -> armWrite
            Job.Gather -> gather
            Job.ReturnKept -> returnKept
            Job.ArmConnect, Job.StartPush, Job.Detach, Job.Drain, Job.EndDrain, Job.Abort -> SeatTask(job)
        }.request()

    /** Starts a connect with [start]; one the kernel cannot finish at once waits for the loop. */
    suspend fun connect(
        dialing: WhileDialing,
        start: ConnectStart,
    ) {
        if (start.start()) return
        suspendCancellableCoroutine { cont ->
            connecting = SeatConnect.Waiting(cont, dialing)
            submit(Job.ArmConnect)
        }
    }

    /** Reads bytes (never empty) within [timeout]; throws [eof] at the end of the stream, [ReadDeadlineExpired] when time ran out. */
    suspend fun read(
        timeout: Duration,
        eof: () -> Throwable,
    ): PlatformBuffer = reader.read(timeout, eof)

    /**
     * Any thread, once: [feed] has this seat's reads from now on, run on the loop's thread (see [SeatReader.push]), after what the
     * connection's reads [held]; [ends] is told how the stream ended. [PushInstall.Busy] while a reader waits.
     */
    fun push(
        feed: com.ditchoom.tcp.FrameFeed<*>,
        held: HeldOver,
        ends: PushEnds,
    ): PushInstall = reader.push(feed, held, ends).also { if (it === PushInstall.Installed) submit(Job.StartPush) }

    /** Any thread: the loop reads again for a receiver that stopped reading (it had a backlog, or a handler suspended). */
    fun resumePush() = submit(Job.ArmRead)

    /** Any thread: a chunk the receiver kept for a suspended handler goes back to the loop's pool, on the loop's thread. */
    fun giveBackKept(chunk: PlatformBuffer) {
        reader.keptReturned(chunk)
        submit(Job.ReturnKept)
    }

    /** Whether the calling thread is this seat's loop thread. */
    fun onLoopThread(): Boolean = loop.onLoop

    /** Any thread: [block] runs on the loop, in a turn of its own; on a worker once the loop stopped, for what it carries (a suspended handler's resumption) must end. */
    fun runOnLoop(block: Runnable) {
        loop.submit(
            object : LoopTask() {
                override fun run(loop: ChannelLoop) = block.run()

                override fun gone(end: LoopStopped) = ownWork.dispatch(kotlin.coroutines.EmptyCoroutineContext, block)
            },
        )
    }

    /** On the loop, for [sentOut]: as ever once the seat left it. */
    fun sentOutNow(): Long = if (key is SeatPlace.Detached) 0L else gathers.sentOut()

    /** Any thread, once: reads and writes still waiting fail, and the loop lets go of the channel. */
    fun close(cause: Throwable = TransportException(ClosedFault.Closed)) {
        if (!life.compareAndSet(SeatLife.Open, SeatLife.Closed(cause))) {
            hand(HandoffKind.CloseClaimLost)
            return
        }
        hand(HandoffKind.CloseClaimWon)
        reader.fail(cause)
        writer.close(cause)
        submit(Job.Detach)
    }

    /**
     * Any thread, once: what [close] does, except that the loop, not the caller, ends the connection. Writes with nothing out fail; a message
     * with a part out goes to its end, and the FIN follows it.
     *
     * The loop then reads and drops what the peer still sends until the peer's own end, and closes the channel: a close with bytes unread
     * would reset the connection, and a reset lets the peer's stack throw away what it has not read yet. [endDrain] ends that wait. A message
     * that is not all out by then is reset instead, since a FIN would tell the peer that the part is all.
     *
     * [ended] runs on the loop once the channel is closed. False when the seat was closed already: the channel is then closed by whoever
     * closed the seat.
     */
    fun finish(ended: Runnable): Boolean {
        if (!life.compareAndSet(SeatLife.Open, SeatLife.Closed(TransportException(ClosedFault.Closed)))) {
            hand(HandoffKind.FinishClaimLost)
            return false
        }
        hand(HandoffKind.FinishClaimWon)
        drained = SeatEnd.Asked(ended)
        reader.fail(closedCause())
        writer.finish(closedCause()) { loop.submit(LastMessageGone()) }
        submit(Job.Drain)
        return true
    }

    /** What the writer's finish queues, once: the last message is out. It may come before the drain begins. */
    private inner class LastMessageGone : LoopTask() {
        override fun run(loop: ChannelLoop) {
            writes = SeatWrites.Over
            try {
                endOurDirection()
            } catch (e: Exception) {
                // The connection was gone already: the seat ends, and the loop goes on.
                failAll(wrapIo(e))
            }
        }

        override fun gone(end: LoopStopped) = Unit
    }

    /**
     * Any thread, after the channel's own close returned, whenever that close ran on a thread other than the loop's: wakes the
     * loop to select once more.
     *
     * The JDK drops a cancelled key at the next select and frees the descriptor of a closed channel only then, and a cancel
     * from another thread does not wake a select in progress. `AbstractSelectionKey.cancel` marks the key invalid first and
     * queues it for the selector second, so the loop's cancel ([detach], run for [close] or [abort]) can find the key already
     * invalid (the closing thread is between the two steps), queue nothing, and let the loop block before the closing thread's
     * queueing lands: the key and the descriptor then stay held. This runs after that queueing is complete, so the pass it
     * causes selects and drops the key. A close on the loop's own thread needs none (its cancel and its close are in order).
     */
    fun channelClosed() = loop.selectAgain()

    /** Any thread: closes the channel on this thread, then tells the loop ([channelClosed]). */
    fun closeChannelFromCaller() {
        channel.closeNow()
        channelClosed()
    }

    /** Any thread: the drain's bound passed; the channel closes now. */
    fun endDrain() = submit(Job.EndDrain)

    /**
     * Any thread, once: what [close] does, and the loop then resets the connection (dropping what is unsent) in place of a
     * graceful close. The seat reads nothing and writes nothing more on the caller's account: only the command it queues.
     */
    fun abort(cause: Throwable = TransportException(ClosedFault.Closed)) {
        // Said before the seat is closed: whatever ends the seat from here on resets ([failAll]).
        val first = aborts.compareAndSet(0, 1)
        if (!life.compareAndSet(SeatLife.Open, SeatLife.Closed(cause))) {
            // A close already began and the channel may still be closing gracefully: the reset still goes out.
            hand(HandoffKind.AbortClaimLost)
            if (first) submit(Job.Abort)
            return
        }
        hand(HandoffKind.AbortClaimWon)
        reader.fail(cause)
        writer.close(cause)
        if (first) submit(Job.Abort)
    }

    override fun ready(ops: Int) {
        hand(HandoffKind.OsReady.of(ops))
        if (draining) {
            if (ops and Ops.READ != 0) drain()
            // The drain may have ended the seat.
            if (!draining) return
        }
        try {
            if (ops and Ops.CONNECT != 0) finishConnect()
            if (ops and Ops.READ != 0 && !draining) {
                // A receiver's code runs in here: nobody of the turn waits for it, and it may wait for one of them.
                if (reader.hasReceiver) loop.wakeHeld()
                if (reader.readable()) {
                    pauseReads()
                } else {
                    drop(Ops.READ)
                    // A full chunk was copied, most often: one of those is what many small ones cost, and nobody waits for a row of them.
                    loop.wakeHeld()
                }
            }
            if (ops and Ops.WRITE != 0) {
                drop(Ops.WRITE)
                channel.roomSeen()
                gathers.resume()
            }
        } catch (e: Exception) {
            failAll(wrapIo(e))
        }
    }

    override fun loopStopped(end: LoopStopped) {
        hand(HandoffKind.LoopEnded)
        failAll(TransportException(ClosedFault.LoopStopped, end.cause))
    }

    /**
     * Loop thread: drops what the peer sent, a bounded amount a turn; the peer's end closes the channel, once our last message is out, and a
     * failure at once.
     */
    private fun drain() {
        try {
            repeat(DRAINS_PER_TURN) {
                val n = channel.discard()
                if (n < 0) return peerFinished()
                // Nothing now. A channel that is short of memory is still ready: asked again at once, it would hold the loop.
                if (n == 0) return pauseReads()
            }
        } catch (e: Exception) {
            endDrained()
        }
    }

    private fun peerFinished() {
        if (goodbye != SeatGoodbye.LastMessage) return endDrained()
        goodbye = SeatGoodbye.LastMessageAlone
        drop(Ops.READ)
    }

    /** Loop thread: the drain is over, whichever way: the seat leaves the loop and the channel closes, with a reset when a message is cut. */
    private fun endDrained() {
        val was = goodbye
        if (was == SeatGoodbye.NotAsked) return
        goodbye = SeatGoodbye.NotAsked
        gathers.abandon(closedCause())
        detach()
        if (was == SeatGoodbye.Said) channel.closeNow() else channel.abortNow()
        drained.tell()
    }

    private fun startDrain() {
        goodbye = SeatGoodbye.LastMessage
        // A write interest stays: the message with a part out waits for the socket. One whose caller gave up, or that never began, is settled now.
        gathers.sweep()
        // Our end first: it needs no watch, and a close whose bytes are all handed over is no reset when the system refuses to watch it.
        endOurDirection()
        want(Ops.READ)
        // What arrived already is dropped now: a loop wakes only for bytes that arrive from here on.
        if (draining) drain()
    }

    /** Loop thread: the FIN, once the close was asked and no message is part out. */
    private fun endOurDirection() {
        if (writes != SeatWrites.Over) return
        when (goodbye) {
            SeatGoodbye.NotAsked, SeatGoodbye.Said -> Unit
            SeatGoodbye.LastMessage -> {
                goodbye = SeatGoodbye.Said
                channel.endOutput()
            }
            SeatGoodbye.LastMessageAlone -> {
                goodbye = SeatGoodbye.Said
                channel.endOutput()
                endDrained()
            }
        }
    }

    private fun finishConnect() {
        val waiting = connecting as? SeatConnect.Waiting ?: return
        val done =
            try {
                channel.finishConnect(waiting.dialing)
            } catch (e: TransportException) {
                // A failed connect closed the channel, and with it the key: nothing is left to drop interest on.
                connecting = SeatConnect.None
                waiting.caller.resumeOffThisThread(Result.failure(e))
                detach()
                return
            }
        if (!done) return
        connecting = SeatConnect.None
        drop(Ops.CONNECT)
        waiting.caller.resumeOffThisThread(Result.success(Unit))
    }

    /** Loop thread: everything waiting on this seat fails with [cause], and the seat leaves the loop. */
    private fun failAll(cause: Throwable) {
        reader.fail(cause)
        val was = goodbye
        // A FIN after a part of a message would tell the peer that the part is all. A reset asked for and not run yet is this one.
        val cut = was == SeatGoodbye.LastMessage || was == SeatGoodbye.LastMessageAlone || gathers.owes || aborts.load() != 0
        gathers.abandon(cause)
        when (val c = connecting) {
            is SeatConnect.Waiting -> c.caller.resumeOffThisThread(Result.failure(cause))
            SeatConnect.None -> Unit
        }
        connecting = SeatConnect.None
        detach()
        goodbye = SeatGoodbye.NotAsked
        if (cut) channel.abortNow() else channel.closeNow()
        drained.tell()
    }

    /** Loop thread, after a read that keeps its interest: the interest waits out the channel's pause, when there is one. */
    private fun pauseReads() {
        val pause = channel.pauseBeforeRead
        if (pause == Duration.ZERO) return
        drop(Ops.READ)
        wantAfter(pause, Ops.READ)
    }

    /** Loop thread: interest in [op] once [pause] is over; at once for none. */
    private fun wantAfter(
        pause: Duration,
        op: Int,
    ) {
        if (pause == Duration.ZERO) return want(op)
        loop.port.arm(
            Nanos(loop.now().value + pause.inWholeNanoseconds),
            Runnable { want(op) },
        )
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
            SeatPlace.Unregistered -> {
                val made = loop.attach(channel.socket, interest, this)
                key = SeatPlace.Registered(made)
                if (made.standing() != SeatStanding.Seated) notWatched(made.standing())
            }
            is SeatPlace.Registered -> {
                if (k.key.standing() == SeatStanding.Seated && k.key.interest != interest) k.key.interest = interest
                if (k.key.standing() != SeatStanding.Seated) notWatched(k.key.standing())
            }
            SeatPlace.Detached -> Unit
        }
    }

    /** The loop does not watch the socket as asked: whatever waits for it would wait for ever, so it fails now. */
    private fun notWatched(standing: SeatStanding) {
        when (standing) {
            // The channel closed under the loop (its key with it): nothing will be ready again.
            SeatStanding.Gone -> failAll(closedCause())
            is SeatStanding.Refused -> failAll(wrapIo(standing.failure))
            SeatStanding.Seated -> Unit
        }
    }

    private fun detach() {
        when (val k = key) {
            is SeatPlace.Registered -> channel.offTheLoop(loop.detach(k.key))
            SeatPlace.Unregistered -> channel.offTheLoop(loop.neverSeated())
            SeatPlace.Detached -> Unit
        }
        key = SeatPlace.Detached
        limit.release()
    }

    private fun run(job: Job) {
        hand(HandoffKind.Taken.of(job))
        try {
            when (job) {
                Job.ArmRead -> want(Ops.READ)
                // A seat that left its loop asks for no write interest: a gather that parked after (its caller was inside its system call
                // then) fails here, or it would wait for a readiness nothing asks for, and its caller could not leave.
                Job.ArmWrite ->
                    if (key is SeatPlace.Detached) {
                        gathers.abandon(
                            closedCause(),
                        )
                    } else {
                        wantAfter(channel.pauseBeforeWrite, Ops.WRITE)
                    }
                Job.ArmConnect -> want(Ops.CONNECT)
                Job.StartPush -> if (reader.startPush()) want(Ops.READ)
                Job.ReturnKept -> reader.returnKept()
                Job.Gather -> if (key is SeatPlace.Detached) gathers.abandon(closedCause()) else gathers.resume()
                Job.Detach -> {
                    gathers.abandon(closedCause())
                    detach()
                }
                Job.Drain -> startDrain()
                Job.EndDrain -> endDrained()
                Job.Abort -> {
                    goodbye = SeatGoodbye.NotAsked
                    gathers.abandon(closedCause())
                    detach()
                    channel.abortNow()
                    drained.tell()
                }
            }
        } catch (e: Exception) {
            failAll(wrapIo(e))
        }
    }

    private fun closedCause(): Throwable =
        when (val now = life.load()) {
            is SeatLife.Closed -> now.cause
            SeatLife.Open -> TransportException(ClosedFault.Closed)
        }

    private fun wrapIo(e: Exception): Throwable = channel.failureOf(e)

    /**
     * One job's task. The loop's inbox queues a kept one at most once: a request made while it is queued is that queued run, one made
     * once it started is a run of its own, as the job reads the seat's state when it runs.
     */
    private inner class SeatTask(
        private val job: Job,
    ) : LoopTask() {
        fun request() {
            hand(HandoffKind.Posted.of(job))
            loop.submit(this)
        }

        override fun run(loop: ChannelLoop) = this@TcpSeat.run(job)

        /** The chunk a receiver gave back goes to the pool all the same: the reader hands it over once, on any thread. */
        override fun gone(end: LoopStopped) = loopStopped(end).also { if (job == Job.ReturnKept) reader.returnKept() }
    }

    private inner class Sides : WriteInterest {
        override val onLoop: Boolean get() = loop.onLoop

        override fun armWrite() = submit(Job.ArmWrite)

        override fun handOff() = submit(Job.Gather)

        /**
         * A task of its own each time: callers that gave up are many and on any thread, and a reused task may sit in the loop's
         * inbox once. Allocated only when a caller gave up on a write that was in a gather.
         */
        override fun sweepSoon() {
            hand(HandoffKind.CancelArrived)
            loop.submit(SweepTask(gathers))
        }

        override fun readySince(now: Long): Long = loop.readySince(now)

        /** A writer gave up with a part of its message out: the connection is reset, since a FIN would tell the peer that the part is all. */
        override fun closeLink() = abort(TransportException(ClosedFault.WriteCancelledInFlight))
    }

    companion object {
        /** The loops every seat of this process runs on, shared with UDP. */
        val loops: ChannelLoopGroup get() = ChannelLoopGroup.shared

        /** The most reads a draining seat makes in one turn of its loop, so a peer that sends without end cannot hold the loop. */
        private const val DRAINS_PER_TURN = 16
    }
}
