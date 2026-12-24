package com.ditchoom.tcp

import com.ditchoom.io.loop.uring.Expiry
import com.ditchoom.io.loop.uring.RingCompletion
import com.ditchoom.io.loop.uring.linux.__kernel_timespec
import com.ditchoom.io.loop.uring.linux.io_uring_prep_poll_add
import com.ditchoom.io.loop.uring.linux.io_uring_prep_timeout
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.alloc
import kotlinx.cinterop.convert
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.ptr
import platform.linux.EPOLLOUT
import platform.linux.EPOLL_CLOEXEC
import platform.linux.EPOLL_CTL_ADD
import platform.linux.epoll_create1
import platform.linux.epoll_ctl
import platform.linux.epoll_event
import platform.posix.POLLERR
import platform.posix.POLLHUP
import platform.posix.POLLIN
import platform.posix.POLLNVAL
import platform.posix.POLLOUT
import platform.posix.close
import kotlin.jvm.JvmInline

/**
 * The wait between a send that was told [StreamAnswer.Again] and the next one. One send's owner at a time.
 *
 * The first time a send gets nowhere it waits for room and no more. When the socket says there is room and the send still moves no byte, the
 * kernel is short of memory: nothing tells when that is over (TCP's own blocking send pauses on a timer there too), so it pauses first, for
 * twice as long each time up to [LONGEST_PAUSE_MILLIS]. A send that moved bytes starts over ([moved]). A wait that said nothing of room, as
 * one that was cancelled, does not count.
 */
internal class SendRoom {
    /** How often in a row the socket said there is room, and the send before it had moved nothing. */
    var fruitless = 0
        private set

    fun moved() {
        fruitless = 0
    }

    /** Waits on the ring, in the write lane: a close or a cancel of the write ends it as it ends a parked send. */
    suspend fun awaitAfter(
        answer: StreamAnswer.Again,
        descriptor: SocketDescriptor,
        fd: Int,
        declined: () -> Boolean,
    ) {
        if (fruitless > 0 || answer == StreamAnswer.Again.Shortage) {
            descriptor.pause(fd, SocketDescriptor.Lane.Write, Expiry.Never, fruitless, declined)
        }
        val said = descriptor.awaitRoom(fd, SocketDescriptor.Lane.Write, Expiry.Never, declined)
        if (said is RingCompletion.Kernel && said.result > 0) fruitless++
    }
}

/**
 * The turns of one TLS call that asks to be made again until it is done. It waits for the socket each time. When the socket said it is ready
 * and the call moved no byte all the same, the kernel is short of memory, and a pause comes first, as in [SendRoom].
 * A plain number: a call that is done at once makes no object for it.
 */
@JvmInline
internal value class TlsTurns private constructor(
    private val fruitless: Int,
) {
    /** The call asked to be made again; [moved] says whether the socket moved a byte for it. */
    fun again(moved: Boolean): TlsTurns = TlsTurns(if (moved) 0 else fruitless + 1)

    /** The step of the pause that is due before the wait, or [NO_PAUSE]: the first call that moves nothing only waits. */
    val pauseStep: Int get() = if (fruitless < 2) NO_PAUSE else fruitless - 2

    companion object {
        const val NO_PAUSE = -1
        val Start = TlsTurns(0)
    }
}

/**
 * Waits until [fd] takes bytes, or has an error to tell. Not by a poll of the socket on the ring, which also completes for POLLRDHUP: an epoll
 * descriptor reports only what it was asked for, errors and hang-ups, and the ring waits for that descriptor. It exists only while a write
 * waits here.
 */
@OptIn(ExperimentalForeignApi::class)
internal suspend fun SocketDescriptor.awaitRoom(
    fd: Int,
    lane: SocketDescriptor.Lane,
    until: Expiry,
    declined: () -> Boolean = NEVER_DECLINED,
): RingCompletion {
    val room = epoll_create1(EPOLL_CLOEXEC)
    // No descriptor or no memory for it: look again after the longest pause.
    if (room < 0) return pause(fd, lane, until, LONGEST_PAUSE_STEP, declined)
    try {
        val watched =
            memScoped {
                val asked = alloc<epoll_event>()
                asked.events = EPOLLOUT.convert()
                epoll_ctl(room, EPOLL_CTL_ADD, fd, asked.ptr)
            }
        if (watched != 0) return pause(fd, lane, until, LONGEST_PAUSE_STEP, declined)
        return submit(fd, lane, until, declined = declined) { sqe, _ -> io_uring_prep_poll_add(sqe, room, POLLIN.convert()) }
    } finally {
        // The ring is done with it: submit returns only then.
        close(room)
    }
}

/** Whether a poll of the socket for POLLOUT that completed with [events] says so, or tells something else (POLLRDHUP). */
internal fun saysRoom(events: Int): Boolean = events and (POLLOUT or POLLERR or POLLHUP or POLLNVAL) != 0

/** A pause on the ring, 2 ms doubled [step] times and [LONGEST_PAUSE_MILLIS] at the most: it ends early for a close, a cancel or [until]. */
@OptIn(ExperimentalForeignApi::class)
internal suspend fun SocketDescriptor.pause(
    fd: Int,
    lane: SocketDescriptor.Lane,
    until: Expiry,
    step: Int,
    declined: () -> Boolean = NEVER_DECLINED,
): RingCompletion =
    memScoped {
        val time = alloc<__kernel_timespec>()
        time.lasts(step)
        submit(fd, lane, until, declined = declined) { sqe, _ -> io_uring_prep_timeout(sqe, time.ptr, 0u, 0u) }
    }

/** [pause] for a call that is in no lane: a connect, or a close's drain. */
@OptIn(ExperimentalForeignApi::class)
internal suspend fun pauseOnRing(
    until: Expiry,
    step: Int,
): RingCompletion =
    memScoped {
        val time = alloc<__kernel_timespec>()
        time.lasts(step)
        submitOnRing(until) { sqe, _ -> io_uring_prep_timeout(sqe, time.ptr, 0u, 0u) }
    }

@OptIn(ExperimentalForeignApi::class)
private fun __kernel_timespec.lasts(step: Int) {
    tv_sec = 0
    tv_nsec = pauseMillis(step) * NANOS_PER_MILLI
}

internal fun pauseMillis(step: Int): Long = minOf(2L shl minOf(step, LONGEST_PAUSE_STEP), LONGEST_PAUSE_MILLIS)

/**
 * Makes [receive] until it answers something else than [StreamAnswer.Again]: the bytes received, 0 for the peer's end. The ring waits for
 * bytes itself, so that answer is a shortage or an interruption, and a pause comes before the next try. [until] is one moment for all of it,
 * and [expired] runs when it has come; [ended] runs for a receive that ended.
 */
internal suspend inline fun SocketDescriptor.receiveAgain(
    fd: Int,
    until: Expiry,
    expired: () -> Nothing,
    ended: (StreamAnswer.Ended) -> Nothing,
    receive: () -> RingCompletion,
): Int {
    var step = 0
    while (true) {
        when (val completion = receive()) {
            is RingCompletion.Kernel -> {
                if (completion.result >= 0) return completion.result
                when (val answer = StreamAnswer.of(-completion.result)) {
                    is StreamAnswer.Ended -> ended(answer)
                    is StreamAnswer.Again -> Unit
                }
            }
            RingCompletion.DeadlineExpired -> expired()
        }
        if (pause(fd, SocketDescriptor.Lane.Read, until, step++) == RingCompletion.DeadlineExpired) expired()
    }
}

private val NEVER_DECLINED: () -> Boolean = { false }
private const val LONGEST_PAUSE_STEP = 6
private const val LONGEST_PAUSE_MILLIS = 100L
private const val NANOS_PER_MILLI = 1_000_000L
