@file:OptIn(InternalIoApi::class, ExperimentalSansIoApi::class, InternalSocketApi::class)

package com.ditchoom.tcp.internal.seat

import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.unwrapFully
import com.ditchoom.io.Begins
import com.ditchoom.io.ChunkedReads
import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.chunk.NowWrite
import com.ditchoom.io.startOwed
import com.ditchoom.io.write
import com.ditchoom.outcome.End
import com.ditchoom.outcome.EndCode
import com.ditchoom.sansio.Clock
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.after
import com.ditchoom.tcp.FeedPort
import com.ditchoom.tcp.FrameFeed
import com.ditchoom.tcp.ReadBufferSource
import com.ditchoom.tcp.TcpConfig
import com.ditchoom.tcp.TcpConnection
import com.ditchoom.tcp.TcpReceiving
import com.ditchoom.tcp.writeGroupWithin
import com.ditchoom.transport.ClosedFault
import com.ditchoom.transport.InternalSocketApi
import com.ditchoom.transport.TransportException
import com.ditchoom.transport.TransportFailure
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.Runnable
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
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

/** The buffers the channel is given for [buffers]; [buffers] itself when they already are. */
internal fun unwrappedAll(buffers: List<ReadBuffer>): List<ReadBuffer> {
    for (i in 0 until buffers.size) if (buffers[i].unwrapFully() !== buffers[i]) return buffers.map { it.unwrapFully() }
    return buffers
}

/** The feed's side on the loop: a pass's replies leave in one write at the end of the pass, with no hop. */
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
        done: Runnable,
    ): Boolean {
        if (!link.takesInPlace(bytes) || !link.isOpen) {
            done.run()
            return true
        }
        val direct = bytes.unwrapFully()
        when (val now = seat.writer.writeNow(direct)) {
            Unit -> return true
            is Throwable -> {
                link.abort()
                return true
            }
            else -> {
                // The socket took part of it, or the link is busy: the rest goes out from a worker, and the queue waits for it.
                CoroutineScope(ioThreads).startOwed(begins = Begins.WhileActive, work = {
                    try {
                        if (now is NowWrite) now.await() else seat.writer.write(direct)
                    } catch (e: Throwable) {
                        link.abort()
                    }
                }) { done.run() }
                return false
            }
        }
    }

    override suspend fun write(
        queued: PlatformBuffer?,
        bytes: ReadBuffer,
    ) {
        if (!link.isOpen) throw TransportException(ClosedFault.Closed)
        if (!link.takesInPlace(bytes) || (queued != null && !link.takesInPlace(queued))) {
            // Memory the channel cannot take as it is: written one after the other, in order.
            if (queued != null) link.write(queued)
            link.write(bytes)
            return
        }
        val second = bytes.unwrapFully()
        if (queued == null) return writeAlone(second)
        val group = listOf(queued.unwrapFully(), second)
        when (val now = seat.writer.writeGroupNow(group)) {
            Unit -> return
            is Throwable -> throw now
            is NowWrite -> now.await()
            else -> seat.writer.writeGroupWithin(group, Duration.INFINITE, link.linkClock)
        }
    }

    private suspend fun writeAlone(direct: ReadBuffer) {
        when (val now = seat.writer.writeNow(direct)) {
            Unit -> return
            is Throwable -> throw now
            is NowWrite -> now.await()
            else -> seat.writer.write(direct)
        }
    }
}

/**
 * [receiver] takes the seat's reads for good and runs on its loop. [reads] is the turn of the connection's reads: it stays taken once this
 * answers [TcpReceiving.Receiving], so no other read begins.
 */
internal fun <L> L.installOnSeat(
    receiver: FrameFeed<*>,
    port: FeedPort,
    reads: Mutex,
): TcpReceiving where L : TcpConnection, L : SeatedLink {
    if (!reads.tryLock()) return TcpReceiving.NotReceiving.AlreadyReading
    receiver.attach(port)
    return when (val installed = linkSeat.push(receiver, PushEnds { state -> receiver.onEnd(endOf(state)) })) {
        PushInstall.Installed -> TcpReceiving.Receiving
        PushInstall.Busy -> {
            reads.unlock()
            TcpReceiving.NotReceiving.AlreadyReading
        }
        is PushInstall.Over -> {
            reads.unlock()
            TcpReceiving.NotReceiving.Ended(endOf(installed.state))
        }
    }
}

private fun TcpConnection.endOf(state: ReadState): End =
    when (state) {
        is ReadState.Failed ->
            (
                try {
                    (scopedReads as ChunkedReads).failure(state.cause)
                } catch (_: Throwable) {
                    null
                }
            ) as? End
                ?: End.Threw(state.cause)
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
