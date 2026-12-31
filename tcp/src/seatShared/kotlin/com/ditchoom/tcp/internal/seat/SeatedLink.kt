@file:OptIn(InternalIoApi::class, ExperimentalSansIoApi::class, InternalSocketApi::class, EngineApi::class)

package com.ditchoom.tcp.internal.seat

import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.unwrapFully
import com.ditchoom.io.Begins
import com.ditchoom.io.ChunkedReads
import com.ditchoom.io.HeldOver
import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.Portion
import com.ditchoom.io.ReadsGiven
import com.ditchoom.io.chunk.NowWrite
import com.ditchoom.io.chunk.WhatWent
import com.ditchoom.io.startOwed
import com.ditchoom.io.write
import com.ditchoom.outcome.End
import com.ditchoom.outcome.EndCode
import com.ditchoom.outcome.Failure
import com.ditchoom.outcome.Outcome
import com.ditchoom.outcome.SendFailed
import com.ditchoom.outcome.TransferFailed
import com.ditchoom.outcome.orReturn
import com.ditchoom.sansio.Clock
import com.ditchoom.sansio.EngineApi
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.after
import com.ditchoom.tcp.FeedPort
import com.ditchoom.tcp.FrameFeed
import com.ditchoom.tcp.ReadBufferSource
import com.ditchoom.tcp.RepliesOut
import com.ditchoom.tcp.TcpConfig
import com.ditchoom.tcp.TcpConnection
import com.ditchoom.tcp.TcpReceiving
import com.ditchoom.tcp.WithinDeadline
import com.ditchoom.tcp.awaitWithin
import com.ditchoom.tcp.of
import com.ditchoom.tcp.withinDeadline
import com.ditchoom.tcp.writeGroupWithin
import com.ditchoom.transport.ClosedFault
import com.ditchoom.transport.InternalSocketApi
import com.ditchoom.transport.TransportException
import com.ditchoom.transport.TransportFailure
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.Runnable
import kotlinx.coroutines.launch
import kotlin.time.Duration

/** A TCP connection whose bytes move on a [TcpSeat], as far as the parts below need it: the same for a NIO channel and a descriptor. */
internal interface SeatedLink {
    val linkSeat: TcpSeat

    /** The connection's clock: every limit counts on it. */
    val linkClock: Clock

    /** Whether the seat's channel takes the memory under [buffer] (its [unwrapFully]) where it lies; other memory is copied first. */
    fun takesInPlace(buffer: ReadBuffer): Boolean
}

/** Whether the channel takes all of [buffers] as they are. */
internal fun SeatedLink.takesAllInPlace(buffers: List<ReadBuffer>): Boolean {
    for (i in 0 until buffers.size) if (!takesInPlace(buffers[i])) return false
    return true
}

/**
 * [takesAllInPlace] for the segments of [portion], looked at in a step of it: between two steps they may be swapped for a copy. False when
 * they are being swapped this moment; the route for memory that is not taken in place writes a copy, which is right for them too.
 */
internal fun SeatedLink.takesAllInPlace(portion: Portion): Boolean {
    if (!portion.beginNow()) return false
    try {
        return takesAllInPlace(portion.segments)
    } finally {
        portion.rest()
    }
}

/** The buffers the channel is given for [buffers]; [buffers] itself when they already are. */
internal fun unwrappedAll(buffers: List<ReadBuffer>): List<ReadBuffer> {
    for (i in 0 until buffers.size) if (buffers[i].unwrapFully() !== buffers[i]) return buffers.map { it.unwrapFully() }
    return buffers
}

/**
 * The feed's side on the loop: a pass's replies leave in one write at the end of the pass, with no hop. What the socket does not take at
 * once waits as long as the connection's [writePolicy][TcpConnection.writePolicy] says, as any other write of it; a deadline is armed only then.
 */
internal class SeatFeedPort<L>(
    private val link: L,
) : FeedPort where L : TcpConnection, L : SeatedLink {
    private val seat: TcpSeat get() = link.linkSeat

    override fun resumeReading() = seat.resumePush()

    override fun giveBack(chunk: PlatformBuffer) = seat.giveBackKept(chunk)

    override fun onLoopThread(): Boolean = seat.onLoopThread()

    override fun runOnLoop(block: Runnable) = seat.runOnLoop(block)

    override fun sendNow(
        bytes: PlatformBuffer,
        out: RepliesOut,
    ): Boolean {
        if (!link.isOpen) return true
        if (!link.takesInPlace(bytes)) return sendFromAWorker(out) { link.write(bytes) }
        val direct = bytes.unwrapFully()
        return when (val now = seat.writer.writeNow(direct)) {
            Unit -> true
            is Throwable -> {
                out.notSent(link.failureOf(now))
                false
            }
            // The socket took part of it, or the link is busy: the rest goes out from a worker, and the queue waits for it.
            else ->
                sendFromAWorker(out) {
                    theRest(now, direct)
                    Outcome.Ok
                }
        }
    }

    private inline fun sendFromAWorker(
        out: RepliesOut,
        crossinline send: suspend () -> Outcome<Unit, Failure>,
    ): Boolean {
        // What a worker that never ran comes to: the connection's threads are gone.
        var came: Outcome<Unit, Failure> = Outcome.failed(End.WeClosed(EndCode.None))
        CoroutineScope(ioThreads).startOwed(begins = Begins.WhileActive, work = {
            came =
                try {
                    send()
                } catch (e: Throwable) {
                    Outcome.failed(link.failureOf(e))
                }
        }) { came.fold({ out.sent() }, { out.notSent(it) }) }
        return false
    }

    override suspend fun write(
        queued: PlatformBuffer?,
        bytes: ReadBuffer,
    ): Outcome<Unit, SendFailed> {
        if (!link.isOpen) return Outcome.failed(link.failureOf(TransportException(ClosedFault.Closed)))
        if (!link.takesInPlace(bytes) || (queued != null && !link.takesInPlace(queued))) {
            // Memory the channel cannot take as it is: written one after the other, in order.
            if (queued != null) link.write(queued).orReturn { return Outcome.failed(it) }
            return link.write(bytes)
        }
        val second = bytes.unwrapFully()
        try {
            if (queued == null) writeAlone(second) else writeGroup(listOf(queued.unwrapFully(), second))
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (e: Exception) {
            return Outcome.failed(link.failureOf(e))
        }
        return Outcome.Ok
    }

    private suspend fun writeGroup(group: List<ReadBuffer>) {
        val within = link.writePolicy.toDuration()
        seat.writer
            .writeGroupWithin(group, within, link.linkClock)
            .orPassed { throw outOfTime(within, it) }
            .let { }
    }

    private suspend fun writeAlone(direct: ReadBuffer) {
        when (val now = seat.writer.writeNow(direct)) {
            Unit -> return
            is Throwable -> throw now
            else -> return theRest(now, direct)
        }
    }

    /** What the socket did not take at once of [direct]: [now] is the write that has begun, or says that none has. */
    private suspend fun theRest(
        now: Any,
        direct: ReadBuffer,
    ) {
        val within = link.writePolicy.toDuration()
        if (within.isInfinite()) {
            if (now is NowWrite) now.await() else seat.writer.write(direct)
            return
        }
        val total = direct.remaining()
        val asks = WhatWent()
        val waited =
            if (now is NowWrite) {
                now.awaitWithin(link.linkClock, within, asks)
            } else {
                withinDeadline(link.linkClock, within) { seat.writer.write(direct, asks).let { } }
            }
        when (waited) {
            is WithinDeadline.Completed -> Unit
            WithinDeadline.Expired -> asks.of(total).orPassed { throw outOfTime(within, it) }.let { }
        }
    }

    /** A reply that did not leave in time ends the connection, whether a part of it is out or none: whoever waits for it waits in vain. */
    private fun outOfTime(
        within: Duration,
        left: Int,
    ): Throwable = TransportException(TransportFailure.Timeout.Write(within, seat.loop.stallNow(), left.toLong()))
}

/** What [thrown], a read's or a write's of the seat, says of the connection. */
private fun TcpConnection.failureOf(thrown: Throwable): TransferFailed =
    try {
        (scopedReads as ChunkedReads).failure(thrown)
    } catch (_: Throwable) {
        End.Threw(thrown)
    }

/**
 * [receiver] takes the seat's reads for good and runs on its loop, with what the connection's reads hold ([given]) before anything the seat
 * has. On a connection that has ended and whose reads still hold bytes it runs on a worker, which reads those and then the end. [whoReads] is whose the connection's reads are: the receiver's once this
 * answers [TcpReceiving.Receiving], so no other read begins.
 */
internal fun <L> L.installOnSeat(
    receiver: FrameFeed<*>,
    given: ReadsGiven,
    port: FeedPort,
    whoReads: WhoReads,
): TcpReceiving where L : TcpConnection, L : SeatedLink {
    val held = given.take()
    val installed =
        whoReads.receiverTakes {
            receiver.attach(port)
            linkSeat.push(
                receiver,
                held,
                PushEnds { state ->
                    if (state.isCut) receiver.onCut(endOf(state)) else receiver.onEnd(endOf(state))
                },
            )
        }
    if (installed !== PushInstall.Installed) given.putBack(held)
    return when (installed) {
        PushInstall.Installed -> TcpReceiving.Receiving
        PushInstall.Busy -> TcpReceiving.NotReceiving.AlreadyReading
        is PushInstall.Over ->
            when (held) {
                is HeldOver.Bytes -> receiver.runOnWorkers(this)
                HeldOver.Nothing -> TcpReceiving.NotReceiving.Ended(endOf(installed.state))
            }
    }
}

/** Whether the connection ended because a write was given up with a part of it out. */
private val ReadState.isCut: Boolean
    get() = this is ReadState.Failed && cause.let { it is TransportException && it.failure == ClosedFault.WriteCancelledInFlight }

private fun TcpConnection.endOf(state: ReadState): End =
    when (state) {
        is ReadState.Failed -> failureOf(state.cause) as? End ?: End.Threw(state.cause)
        else -> End.PeerFinished
    }

/** The end of every receiver whose connection was closed by this side before it began. */
internal fun closedBeforeReceiving(): TcpReceiving = TcpReceiving.NotReceiving.Ended(End.WeClosed(EndCode.None))

/** A deadline abandons only the wait: what the loop reads meanwhile is the next read's. */
internal suspend fun TcpSeat.awaitBytes(
    deadline: Duration,
    eof: () -> Throwable,
): PlatformBuffer {
    try {
        return read(deadline, eof)
    } catch (expired: ReadDeadlineExpired) {
        throw TransportException(TransportFailure.Timeout.Read(deadline, expired.stall))
    }
}

/**
 * A graceful end of the seat on its loop, over at the peer's own end or [limit] on [clock] from this call (see [TcpSeat.finish]). False when
 * the seat was closed already: the channel is then closed by whoever closed the seat.
 */
internal fun TcpSeat.finishWithin(
    limit: Duration,
    clock: Clock,
): Boolean {
    lateinit var timer: Job
    val ended = Runnable { timer.cancel() }
    // The limit counts from this close, read here: read in the coroutine it would be read whenever a worker got to it.
    val until = clock.now().after(limit)
    timer =
        CoroutineScope(ioThreads).launch(start = CoroutineStart.LAZY) {
            clock.sleepUntil(until)
            endDrain()
        }
    if (finish(ended)) {
        timer.start()
        return true
    }
    timer.cancel()
    return false
}

/**
 * The end a connection's close gives its seat, whatever the platform: the graceful one within [limit] on [clock], or, on a seat that ended
 * before (a message was cut), the reset that end asked for. Nobody else ends the socket: an end put on the wire beside that reset could pass
 * it, and would tell the peer that a part of a message is all.
 */
internal fun TcpSeat.endWithin(
    limit: Duration,
    clock: Clock,
) {
    if (!finishWithin(limit, clock)) abort()
}

/** The read buffers of every seat on the default factory: what one connection's read gave back, the next one's takes. */
internal val sharedSeatReads: ReadBufferSource by lazy { ReadBufferSource(TcpConfig.Default) }
