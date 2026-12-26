@file:OptIn(ExperimentalForeignApi::class, InternalIoApi::class)

package com.ditchoom.tcp.internal.seat

import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.managedMemoryAccess
import com.ditchoom.buffer.nativeMemoryAccess
import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.loop.EpollFailure
import com.ditchoom.io.loop.LastWord
import com.ditchoom.io.loop.OffThePoller
import com.ditchoom.io.loop.SeatedDescriptor
import com.ditchoom.io.loop.SocketRef
import com.ditchoom.tcp.OurDirection
import com.ditchoom.tcp.StreamAnswer
import com.ditchoom.tcp.WhileDialing
import com.ditchoom.tcp.mapErrnoToException
import com.ditchoom.tcp.notDialing
import com.ditchoom.tcp.pauseMillis
import com.ditchoom.tcp.receiveFailure
import com.ditchoom.tcp.seat.ditchoom_seat_connected
import com.ditchoom.tcp.seat.ditchoom_seat_drop
import com.ditchoom.tcp.seat.ditchoom_seat_most_parts
import com.ditchoom.tcp.seat.ditchoom_seat_part
import com.ditchoom.tcp.seat.ditchoom_seat_recv
import com.ditchoom.tcp.seat.ditchoom_seat_round_trip
import com.ditchoom.tcp.seat.ditchoom_seat_send
import com.ditchoom.tcp.seat.ditchoom_seat_send_parts
import com.ditchoom.tcp.seat.ditchoom_seat_unsent
import com.ditchoom.tcp.seat.ditchoom_seat_unsent_limit
import com.ditchoom.tcp.sendFailure
import com.ditchoom.transport.ClosedFault
import com.ditchoom.transport.IoFault
import com.ditchoom.transport.TransportException
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.Pinned
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.pin
import kotlinx.cinterop.toLong
import kotlinx.cinterop.usePinned
import platform.posix.ENOTCONN
import platform.posix.SHUT_WR
import platform.posix.errno
import platform.posix.shutdown
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds

/** Why the system gave a socket no loop, or a loop did not watch it: the kernel's own word (no descriptor left, no memory), or that no loop runs. */
internal fun notSeated(
    failure: Throwable,
    dialing: WhileDialing,
): Throwable =
    when (failure) {
        is EpollFailure -> mapErrnoToException(failure.errno, "epoll", dialing)
        else -> TransportException(ClosedFault.LoopStopped, failure)
    }

/** Whether the channel takes [buffer]'s memory where it lies: native, or an array that can be pinned for the call. */
internal fun takenInPlace(buffer: ReadBuffer): Boolean = buffer.nativeMemoryAccess != null || buffer.managedMemoryAccess != null

/**
 * [SeatChannel] on a non-blocking descriptor: one `recv` into the buffer, one `send` for a lone buffer and one `sendmsg` for several. The
 * calls move the buffers' positions past what they moved, as a NIO channel does. Every errno is judged by [StreamAnswer]: only one that
 * ends the connection is thrown, and "no memory now" is a pause, never an end and never a call made again at once.
 */
internal class LinuxSeatChannel(
    private val descriptor: SeatedDescriptor,
    private val ourDirection: OurDirection,
) : SeatChannel {
    override val socket: SocketRef get() = descriptor.ref

    private val shortReads = Fruitless()
    private val shortWrites = Fruitless()

    override val pauseBeforeRead: Duration get() = shortReads.pause
    override val pauseBeforeWrite: Duration get() = shortWrites.pause

    override fun roomSeen() = shortWrites.ready()

    override fun read(into: PlatformBuffer): Int {
        val at = into.position()
        val room = into.remaining()
        val native = into.nativeMemoryAccess
        val managed = into.managedMemoryAccess
        val got =
            when {
                native != null -> receive(native.nativeAddress + at, room)
                managed != null -> managed.backingArray.usePinned { receive(it.addressOf(managed.arrayOffset + at).toLong(), room) }
                // Received into its own memory or not at all: a staged copy would take the bytes and could lose them.
                else -> throw TransportException(IoFault.BufferNotAddressable)
            }
        if (got > 0) {
            shortReads.moved()
            into.position(at + got)
            return got
        }
        return if (got == 0) END else nothingRead(got)
    }

    private fun receive(
        address: Long,
        room: Int,
    ): Int = descriptor.use(GONE) { fd -> ditchoom_seat_recv(fd, address, room) }

    /** What a receive that answered [refused] (negative) leaves the seat to do: wait (0), or fail. */
    private fun nothingRead(refused: Int): Int {
        if (refused == GONE) throw TransportException(ClosedFault.Closed)
        when (val answer = StreamAnswer.of(-refused)) {
            StreamAnswer.Again.Shortage -> shortReads.shortage()
            StreamAnswer.Again.NotReady, StreamAnswer.Again.Interrupted -> Unit
            is StreamAnswer.Ended -> throw receiveFailure(answer)
        }
        return 0
    }

    override fun discard(): Int {
        val dropped = descriptor.use(GONE) { fd -> ditchoom_seat_drop(fd, DROPPED_AT_ONCE) }
        return when {
            dropped > 0 -> {
                shortReads.moved()
                dropped
            }
            dropped == 0 -> END
            else -> nothingRead(dropped)
        }
    }

    override fun write(
        sources: Array<ReadBuffer?>,
        count: Int,
    ): Long {
        val sent = if (count == 1) sendLone(sources[0]!!) else sendAll(sources, count)
        if (sent >= 0) {
            if (sent > 0) shortWrites.moved() else shortWrites.nothingMoved()
            return sent
        }
        if (sent == GONE.toLong()) throw TransportException(ClosedFault.Closed)
        when (val answer = StreamAnswer.of(-sent.toInt())) {
            StreamAnswer.Again.Shortage -> shortWrites.shortage()
            StreamAnswer.Again.NotReady, StreamAnswer.Again.Interrupted -> shortWrites.nothingMoved()
            is StreamAnswer.Ended -> throw ourDirection.sendFailure(answer, "send")
        }
        return 0L
    }

    private fun sendLone(buffer: ReadBuffer): Long {
        val at = buffer.position()
        val length = buffer.remaining()
        val native = buffer.nativeMemoryAccess
        val sent =
            if (native != null) {
                send(native.nativeAddress + at, length)
            } else {
                val managed = buffer.managedMemoryAccess ?: throw TransportException(IoFault.BufferNotAddressable)
                managed.backingArray.usePinned { send(it.addressOf(managed.arrayOffset + at).toLong(), length) }
            }
        if (sent > 0) buffer.position(at + sent)
        return sent.toLong()
    }

    private fun send(
        address: Long,
        length: Int,
    ): Int = descriptor.use(GONE) { fd -> ditchoom_seat_send(fd, address, length) }

    /** The sources as gathers of at most [MOST_PARTS] parts, the next only after one that went whole. */
    private fun sendAll(
        sources: Array<ReadBuffer?>,
        count: Int,
    ): Long {
        var total = 0L
        var from = 0
        while (from < count) {
            val until = minOf(from + MOST_PARTS, count)
            val sent = sendParts(sources, from, until)
            // A failure after a part that went is the next call's to tell: what went is counted first.
            if (sent < 0) return if (total > 0) total else sent.toLong()
            total += sent
            if (!movePast(sources, from, until, sent)) return total
            from = until
        }
        return total
    }

    private fun sendParts(
        sources: Array<ReadBuffer?>,
        from: Int,
        until: Int,
    ): Int {
        var pins: Array<Pinned<*>?> = NO_PINS
        try {
            for (i in from until until) {
                val buffer = sources[i]!!
                val native = buffer.nativeMemoryAccess
                val address =
                    if (native != null) {
                        native.nativeAddress + buffer.position()
                    } else {
                        val managed = buffer.managedMemoryAccess ?: throw TransportException(IoFault.BufferNotAddressable)
                        if (pins === NO_PINS) pins = arrayOfNulls(until - from)
                        val pin = managed.backingArray.pin()
                        pins[i - from] = pin
                        pin.addressOf(managed.arrayOffset + buffer.position()).toLong()
                    }
                ditchoom_seat_part(i - from, address, buffer.remaining())
            }
            return descriptor.use(GONE) { fd -> ditchoom_seat_send_parts(fd, until - from) }
        } finally {
            for (pin in pins) pin?.unpin()
        }
    }

    /** Moves the positions past [sent] bytes; whether that was all of them. */
    private fun movePast(
        sources: Array<ReadBuffer?>,
        from: Int,
        until: Int,
        sent: Int,
    ): Boolean {
        var left = sent
        for (i in from until until) {
            val buffer = sources[i]!!
            val taken = minOf(left, buffer.remaining())
            buffer.position(buffer.position() + taken)
            left -= taken
            if (buffer.remaining() > 0) return false
        }
        return true
    }

    override fun finishConnect(dialing: WhileDialing): Boolean {
        val answer = descriptor.use(GONE) { fd -> ditchoom_seat_connected(fd) }
        return when (answer) {
            0 -> true
            STILL_CONNECTING -> false
            GONE -> throw TransportException(ClosedFault.Closed)
            else -> throw mapErrnoToException(answer, "connect", dialing)
        }
    }

    override fun closeNow() = descriptor.shut(LastWord.End)

    override fun abortNow() = descriptor.shut(LastWord.Reset)

    override fun offTheLoop(proof: OffThePoller) = descriptor.leave(proof)

    override fun endOutput() {
        descriptor.use(ENOTCONN) { fd -> shutdown(fd, SHUT_WR) }
    }

    /** Our direction ends for a caller that asked (`closeWrite`): a refusal is the connection's end, told as such. */
    fun finishWrites() {
        val refused = descriptor.use(ENOTCONN) { fd -> if (shutdown(fd, SHUT_WR) == 0) 0 else errno }
        if (refused != 0) throw mapErrnoToException(refused, "shutdown")
    }

    override fun failureOf(failure: Exception): Throwable = notSeated(failure, notDialing("epoll_ctl"))

    private companion object {
        /** No errno and no count: the descriptor was shut before the call. */
        const val GONE = Int.MIN_VALUE

        /** The end of the peer's stream, as [ChannelRead.read] answers it. */
        const val END = -1
        const val STILL_CONNECTING = -1

        /** How much a close throws away in one call. */
        const val DROPPED_AT_ONCE = 1 shl 20
        val MOST_PARTS = ditchoom_seat_most_parts()
        val NO_PINS = arrayOfNulls<Pinned<*>>(0)
    }
}

/**
 * How often in a row a call moved nothing where it could have: the kernel said it is short of memory, or said "ready" and then took nothing (a
 * send under memory pressure answers EAGAIN on a writable socket). The first of them pauses 2 ms, each further one twice as long, up to 100.
 * One thread at a time, the side's owner.
 */
internal class Fruitless {
    private enum class Told { Nothing, Ready }

    private var told = Told.Nothing
    private var inARow = 0

    val pause: Duration get() = if (inARow == 0) Duration.ZERO else pauseMillis(inARow - 1).milliseconds

    fun ready() {
        told = Told.Ready
    }

    fun moved() {
        told = Told.Nothing
        inARow = 0
    }

    fun nothingMoved() {
        if (told == Told.Ready) shortage()
    }

    fun shortage() {
        told = Told.Nothing
        inARow++
    }
}

/** The unsent limit's calls on a seated descriptor: none is made once it was shut. */
internal class LinuxUnsentSocket(
    private val descriptor: SeatedDescriptor,
) : UnsentSocket {
    override fun setUnsentLowat(bytes: Int): Boolean = descriptor.use(ENOTCONN) { fd -> ditchoom_seat_unsent_limit(fd, bytes) } == 0

    override fun unsent(): Long = descriptor.use(-1L) { fd -> ditchoom_seat_unsent(fd) }

    override fun roundTripNanos(): Long = descriptor.use(0L) { fd -> ditchoom_seat_round_trip(fd) }
}
