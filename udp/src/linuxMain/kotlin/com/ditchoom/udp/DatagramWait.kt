@file:OptIn(ExperimentalForeignApi::class, ExperimentalDatagramApi::class, InternalIoApi::class)

package com.ditchoom.udp

import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.loop.ChannelLoopGroup
import com.ditchoom.io.loop.CountedSocket
import com.ditchoom.io.loop.Ops
import com.ditchoom.io.loop.PollHandle
import com.ditchoom.io.loop.Readiness
import com.ditchoom.io.loop.Reports
import com.ditchoom.io.loop.SocketRef
import com.ditchoom.io.loop.edge.ReadinessSeat
import com.ditchoom.io.loop.edge.closedErrno
import com.ditchoom.io.loop.uring.IoUringManager
import com.ditchoom.io.loop.uring.linux.io_uring_prep_nop
import com.ditchoom.io.loop.uring.linux.io_uring_prep_recvmsg
import com.ditchoom.io.loop.uring.linux.msghdr
import com.ditchoom.transport.ExperimentalDatagramApi
import com.ditchoom.transport.datagram.close
import com.ditchoom.udp.linux.socket_recvmsg_now
import kotlinx.cinterop.CPointer
import kotlinx.cinterop.ExperimentalForeignApi
import platform.posix.EAGAIN
import platform.posix.EBADF
import kotlin.concurrent.AtomicLong
import kotlin.concurrent.AtomicReference

/** How one datagram channel waits for the next datagram. The channel counts who is inside; a wait names its descriptor only for one that is. */
internal interface DatagramWait {
    /** An admitted receiver found nothing queued: the length received into [msg], or the negative errno. */
    suspend fun receive(msg: CPointer<msghdr>): Int

    /** The channel is closed, its closer still counted in: a wait under way ends, and none begins any more. */
    fun closeBegins()

    /** The descriptor is closed. */
    fun closeEnded()
}

/** The engine that carries a channel's wait. */
internal fun interface DatagramWaits {
    fun of(
        channel: LinuxDatagramChannelCore,
        fd: Int,
    ): DatagramWait

    companion object {
        /** On the process's shared loops, over epoll: the default. */
        val OnTheLoops = DatagramWaits { channel, fd -> EpollDatagramWait(channel, fd, ChannelLoopGroup.shared) }

        /** [OnTheLoops], on loops of the caller's own. */
        fun on(loops: ChannelLoopGroup) = DatagramWaits { channel, fd -> EpollDatagramWait(channel, fd, loops) }

        /** On the process's io_uring. */
        val OnTheRing = DatagramWaits { channel, fd -> RingDatagramWait(channel, fd) }
    }
}

/**
 * Waits on a loop until the socket is readable, then receives on the receiver's own thread.
 *
 * From the first wait on the loop is a party that names the descriptor, until it proved that it does not watch the number any more: only then
 * may it be closed. Before that wait it never heard of the socket, so a channel nobody waited on is closed by its close itself.
 */
private class EpollDatagramWait(
    private val channel: LinuxDatagramChannelCore,
    private val fd: Int,
    loops: ChannelLoopGroup,
) : DatagramWait {
    private enum class Loop { NeverAsked, IsAParty, Closed }

    private val asked = AtomicReference(Loop.NeverAsked)

    private val counted: CountedSocket

    private val seat: ReadinessSeat

    init {
        // First, as it alone may be refused: nothing is counted yet then, and the descriptor is still the opener's to close.
        val loop = loops.next { none -> throw none }
        counted = CountedSocket()
        // Told once for what arrives: a receiver waits only after a receive that found nothing, and between two waits the interest stays.
        val watched = SocketRef { if (channel.isClosed) PollHandle.NotPolled else PollHandle.Descriptor(fd, Reports.OnArrival) }
        seat =
            ReadinessSeat(
                watched,
                Ops.READ,
                loop,
                offTheLoop = { channel.leaveWithoutWaiting() },
            ) { stopped -> channel.endedBy(stopped.cause) }
    }

    /** For the one receiver, who is inside: the loop is counted in before it is asked. Not when a close came first, which saw no loop to tell. */
    private fun askTheLoop(): Loop {
        val now = asked.value
        if (now != Loop.NeverAsked) return now
        if (channel.enterForGood() == LastOutHandoff.Admission.Refused) return Loop.Closed
        if (asked.compareAndSet(Loop.NeverAsked, Loop.IsAParty)) return Loop.IsAParty
        channel.leaveWithoutWaiting()
        return Loop.Closed
    }

    override suspend fun receive(msg: CPointer<msghdr>): Int {
        if (askTheLoop() == Loop.Closed) return -EBADF
        while (true) {
            when (seat.awaitIncoming()) {
                Readiness.Refused, Readiness.Closed -> return seat.closedErrno()
                Readiness.Ready -> Unit
            }
            val got = if (channel.isClosed) -EBADF else socket_recvmsg_now(fd, msg)
            if (got != -EAGAIN) return got
        }
    }

    override fun closeBegins() {
        counted.closeBegins()
        when (asked.getAndSet(Loop.Closed)) {
            Loop.IsAParty -> seat.close()
            Loop.NeverAsked, Loop.Closed -> Unit
        }
    }

    override fun closeEnded() = counted.closed()
}

/**
 * Receives on the process's io_uring.
 *
 * The submission is built on the ring's thread, after a queue, so the number it names is read there: a close that was already asked for makes
 * it a nop. The close cancels by the submission's `user_data` and not by descriptor, which would put the number into yet another submission.
 * Both are taken by the ring's one loop, so they are ordered, and either order is right: the receive prepared first stored its number, which
 * the cancel reads there; the cancel prepared first finds none, and the receive prepared after it sees the closed channel.
 */
internal class RingDatagramWait(
    private val channel: LinuxDatagramChannelCore,
    private val fd: Int,
    /** Runs after the receiver was counted in and before its submission is queued: the window in which a freed number could be named. */
    private val beforeSubmit: suspend () -> Unit = {},
) : DatagramWait {
    /** This socket's place in the ring's count of open sockets. */
    private val seat = IoUringManager.onSocketOpened()

    /** The `user_data` of the receive under way, or [NO_OP_IN_FLIGHT]. Written and read on the ring's thread, but for its end. */
    private val inFlightReceive = AtomicLong(NO_OP_IN_FLIGHT)

    override suspend fun receive(msg: CPointer<msghdr>): Int {
        beforeSubmit()
        val landed =
            submitOnRing { sqe, userData ->
                if (channel.isClosed) {
                    io_uring_prep_nop(sqe)
                } else {
                    inFlightReceive.value = userData
                    io_uring_prep_recvmsg(sqe, fd, msg, 0u)
                }
            }
        inFlightReceive.value = NO_OP_IN_FLIGHT
        return landed
    }

    override fun closeBegins() {
        // Before the closer leaves, so before anybody can release: a test's end, and whoever else asks, waits for that.
        IoUringManager.onCloseBegun()
        IoUringManager.cancelOperation { inFlightReceive.value }
    }

    override fun closeEnded() {
        seat.close()
        IoUringManager.onCloseEnded()
    }

    private companion object {
        /** The ring counts its numbers up from 1, and 0 is its own wake: no receive ever has it. */
        const val NO_OP_IN_FLIGHT = 0L
    }
}
