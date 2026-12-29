@file:OptIn(ExperimentalForeignApi::class)

package com.ditchoom.io.loop

import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.loop.epoll.ditchoom_epoll_wait_millis
import com.ditchoom.io.loop.epoll.ditchoom_epoll_wait_nanos
import kotlinx.cinterop.CArrayPointer
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.allocArray
import kotlinx.cinterop.convert
import kotlinx.cinterop.free
import kotlinx.cinterop.get
import kotlinx.cinterop.nativeHeap
import kotlinx.cinterop.ptr
import kotlinx.cinterop.set
import platform.linux.EFD_CLOEXEC
import platform.linux.EFD_NONBLOCK
import platform.linux.EPOLLERR
import platform.linux.EPOLLET
import platform.linux.EPOLLHUP
import platform.linux.EPOLLIN
import platform.linux.EPOLLOUT
import platform.linux.EPOLL_CLOEXEC
import platform.linux.EPOLL_CTL_ADD
import platform.linux.EPOLL_CTL_DEL
import platform.linux.EPOLL_CTL_MOD
import platform.linux.epoll_create1
import platform.linux.epoll_ctl
import platform.linux.epoll_event
import platform.linux.eventfd
import platform.posix.EBADF
import platform.posix.EINTR
import platform.posix.ENOSYS
import platform.posix.EPERM
import platform.posix.close
import platform.posix.errno
import kotlin.concurrent.atomics.AtomicInt
import kotlin.concurrent.atomics.decrementAndFetch
import kotlin.concurrent.atomics.incrementAndFetch

/** What the kernel refused, to make the poller or to watch a descriptor: [errno] says what. */
@InternalIoApi
class EpollFailure(
    val errno: Int,
    message: String,
) : RuntimeException(message)

/** An epoll descriptor's registration on a [SeatPoller]. Loop thread only. */
@InternalIoApi
actual class SeatKey internal constructor(
    private val on: Seating,
    internal val token: Int,
    internal val fd: Int,
    private var wanted: Int,
    actual val reports: Reports,
) {
    /** Whether the descriptor is on a poller: a key made for a socket that was not seated is not. */
    internal sealed interface Seating {
        class Unseated(
            val why: SeatStanding,
        ) : Seating

        class On(
            val poller: SeatPoller,
        ) : Seating
    }

    private var stands: SeatStanding =
        when (on) {
            is Seating.On -> SeatStanding.Seated
            is Seating.Unseated -> on.why
        }

    actual fun standing(): SeatStanding = stands

    actual var interest: Int
        get() = wanted
        set(value) {
            if (stands != SeatStanding.Seated || value == wanted || on !is Seating.On) return
            stands = on.poller.rearm(this, value)
            if (stands == SeatStanding.Seated) wanted = value
        }

    internal fun end() {
        stands = SeatStanding.Gone
    }
}

/**
 * The Linux seat poller: one epoll instance and a [WakeDescriptor] another thread writes to end a wait. A socket is a descriptor
 * ([PollHandle.Descriptor]); its token rides in the event, so a ready event names its seat with no lookup and no allocation. The
 * ready events land in one array made when the poller is.
 *
 * Sockets are level-triggered ([Reports.WhileReady]) unless they ask for [Reports.OnArrival], like the JDK's selector: a seat stops after a bounded number of calls a turn and is told again at the
 * next, so one seat logic serves both, and bytes that came between a read that found nothing and the interest asked for after it are
 * reported when that interest is set. The wake alone is edge-triggered: it is never read.
 *
 * [Ops] map as the JDK's do: `READ` and `ACCEPT` are `EPOLLIN`, `WRITE` and `CONNECT` are `EPOLLOUT`; an error or hang-up is
 * reported as every op the socket asked for, so the owner's next read or write meets it. An interest of none takes the
 * descriptor out of the epoll set (epoll reports an error or hang-up whatever the mask says, which a selector does not).
 *
 * The kernel drops a descriptor from the set by itself only when every copy of the open socket is closed (epoll(7)), and a program that
 * was started may hold a copy. So a seat's descriptor is closed after it left the set, never before: [SeatedDescriptor] asks for the
 * [OffThePoller] that [ChannelLoop.detach] gives. One closed under the poller all the same reads [SeatStanding.Gone] once its number is
 * another seat's, or [SeatStanding.Refused] at its next change.
 *
 * What the kernel refuses is an answer ([SeatStanding.Refused]): no memory, the user's limit of watches (`max_user_watches`), a kind of
 * descriptor that cannot be waited for. A refused change leaves the kernel's old mask, and [unseat] still takes the descriptor out.
 */
@LoopOnly
internal actual class SeatPoller : Poller {
    private val epfd: Int
    private val wakes: WakeDescriptor

    /** Made once the descriptors are there, so that a refusal of one leaves no memory behind. */
    private val events: CArrayPointer<epoll_event>

    /** Which call waits: the one that counts nanoseconds until a kernel (or a sandbox) says that it has none. */
    private var waits = WaitCall.Nanos

    // Per token: the descriptor and the Ops the socket asked for; fd -1 is a vacant token.
    private var fds = IntArray(INITIAL_TOKENS) { VACANT }
    private var interests = IntArray(INITIAL_TOKENS)

    // A stale key's next change, or its unseat, must not reach the socket that got its descriptor's number since.
    private val holders = DescriptorHolders()

    // The state of a poller shared with the threads that wake it: whoever writes the eventfd is counted in, and close waits them out.
    private val closed = AtomicInt(0)
    private val waking = AtomicInt(0)

    init {
        val created = epoll_create1(EPOLL_CLOEXEC)
        if (created < 0) throw EpollFailure(errno, "epoll_create1 failed: errno=$errno")
        epfd = created
        wakes =
            try {
                openWakeDescriptor()
            } catch (refused: EpollFailure) {
                close(epfd)
                throw refused
            }
        events = nativeHeap.allocArray(EVENTS + 1)
        if (ctl(EPOLL_CTL_ADD, wakes.fd, EPOLLIN or EPOLLET, WAKE_TOKEN) < 0) {
            val failed = errno
            wakes.close()
            close(epfd)
            nativeHeap.free(events)
            throw EpollFailure(failed, "epoll_ctl on the wake descriptor failed: errno=$failed")
        }
    }

    private fun ctl(
        op: Int,
        fd: Int,
        mask: UInt,
        token: ULong,
    ): Int {
        val event = events[EVENTS]
        event.events = mask
        event.data.u64 = token
        return epoll_ctl(epfd, op, fd, event.ptr)
    }

    private fun maskOf(
        interest: Int,
        reports: Reports = Reports.WhileReady,
    ): UInt {
        var mask = if (reports == Reports.OnArrival) EPOLLET else 0u
        if (interest and (Ops.READ or Ops.ACCEPT) != 0) mask = mask or EPOLLIN
        if (interest and (Ops.WRITE or Ops.CONNECT) != 0) mask = mask or EPOLLOUT
        return mask
    }

    private fun store(
        token: Int,
        fd: Int,
        interest: Int,
    ) {
        if (token >= fds.size) {
            var size = fds.size
            while (size <= token) size *= 2
            val oldFds = fds
            val oldInterests = interests
            fds = IntArray(size) { if (it < oldFds.size) oldFds[it] else VACANT }
            interests = IntArray(size) { if (it < oldInterests.size) oldInterests[it] else 0 }
        }
        fds[token] = fd
        interests[token] = interest
        holders.hold(fd, token)
    }

    /** Seats [socket] for [ops], reported as [token]; one the OS refuses (closed, or not a descriptor) says so in its key's standing. */
    actual fun seat(
        socket: SocketRef,
        ops: Int,
        token: Int,
    ): SeatKey {
        val watched =
            when (val handle = socket.pollHandle()) {
                is PollHandle.Descriptor -> handle
                PollHandle.NotPolled -> return SeatKey(SeatKey.Seating.Unseated(SeatStanding.Gone), token, VACANT, ops, Reports.WhileReady)
            }
        val fd = watched.fd
        if (ops != 0 && ctl(EPOLL_CTL_ADD, fd, maskOf(ops, watched.reports), token.toULong()) < 0) {
            return SeatKey(SeatKey.Seating.Unseated(SeatStanding.Refused(refusal("watch"))), token, VACANT, ops, watched.reports)
        }
        store(token, fd, ops)
        return SeatKey(SeatKey.Seating.On(this), token, fd, ops, watched.reports)
    }

    /** Ends [key]'s seat and returns the token it was reported as. An interest of none is out of the kernel's set already: no call for it. */
    actual fun unseat(key: SeatKey): Int {
        if (key.fd != VACANT) {
            if (interests[key.token] != 0 && holders.holds(key.fd, key.token)) ctl(EPOLL_CTL_DEL, key.fd, 0u, 0uL)
            holders.release(key.fd, key.token)
            fds[key.token] = VACANT
        }
        key.end()
        return key.token
    }

    /** Moves [key] from the ops the kernel watches it for to [to]. */
    internal fun rearm(
        key: SeatKey,
        to: Int,
    ): SeatStanding {
        // The number was closed and given to another seat: this key's socket is gone, whatever the kernel would answer for the number.
        if (!holders.holds(key.fd, key.token)) return SeatStanding.Gone
        val from = interests[key.token]
        val done =
            when {
                to == 0 -> ctl(EPOLL_CTL_DEL, key.fd, 0u, 0uL)
                from == 0 -> ctl(EPOLL_CTL_ADD, key.fd, maskOf(to, key.reports), key.token.toULong())
                else -> ctl(EPOLL_CTL_MOD, key.fd, maskOf(to, key.reports), key.token.toULong())
            }
        if (done < 0 && to != 0) return SeatStanding.Refused(refusal("change"))
        interests[key.token] = to
        return SeatStanding.Seated
    }

    private fun refusal(change: String): EpollFailure {
        val failed = errno
        return EpollFailure(failed, "epoll_ctl refused to $change a descriptor: errno=$failed")
    }

    actual override fun add(
        socket: SocketRef,
        token: Int,
    ): PollerAnswer {
        val fd =
            when (val handle = socket.pollHandle()) {
                is PollHandle.Descriptor -> handle.fd
                PollHandle.NotPolled -> return PollerAnswer.Taken
            }
        if (ctl(EPOLL_CTL_ADD, fd, maskOf(Ops.READ), token.toULong()) < 0) return refused("add")
        store(token, fd, Ops.READ)
        return PollerAnswer.Taken
    }

    private fun refused(change: String) = PollerAnswer.Refused(refusal(change))

    actual override fun remove(token: Int) {
        if (token >= fds.size || fds[token] == VACANT) return
        if (interests[token] != 0 && holders.holds(fds[token], token)) ctl(EPOLL_CTL_DEL, fds[token], 0u, 0uL)
        holders.release(fds[token], token)
        fds[token] = VACANT
    }

    actual override fun interest(
        token: Int,
        write: WriteInterest,
    ): PollerAnswer {
        if (token >= fds.size || fds[token] == VACANT) return PollerAnswer.Taken
        if (!holders.holds(fds[token], token)) {
            return PollerAnswer.Refused(EpollFailure(EBADF, "the descriptor was closed, and its number is another socket's"))
        }
        val wanted =
            when (write) {
                WriteInterest.None -> Ops.READ
                WriteInterest.Wanted -> Ops.READ or Ops.WRITE
                WriteInterest.Alone -> Ops.WRITE
            }
        val from = interests[token]
        if (from == wanted) return PollerAnswer.Taken
        val done =
            if (from ==
                0
            ) {
                ctl(EPOLL_CTL_ADD, fds[token], maskOf(wanted), token.toULong())
            } else {
                ctl(EPOLL_CTL_MOD, fds[token], maskOf(wanted), token.toULong())
            }
        if (done < 0) return refused("change")
        interests[token] = wanted
        return PollerAnswer.Taken
    }

    actual override fun await(
        until: NextDue,
        ready: ReadyTokens,
        now: Nanos,
    ): WakeCause {
        ready.clear()
        val found = waitFor(until.fold(none = { NO_END }, due = { due -> maxOf(due - now.value, 0L) }))
        var seen = 0
        var woken = false
        if (found < 0) {
            // A signal ended the wait: nothing is ready, and the loop looks again. Anything else is the kernel refusing the poller.
            if (found != -EINTR) throw EpollFailure(-found, "epoll_wait failed: errno=${-found}")
        } else {
            for (i in 0 until found) {
                val event = events[i]
                val token = event.data.u64
                if (token == WAKE_TOKEN) {
                    woken = true
                    continue
                }
                val index = token.toInt()
                if (index >= fds.size || fds[index] == VACANT) continue
                val asked = interests[index]
                val bits = event.events
                val failing = bits and (EPOLLERR or EPOLLHUP) != 0u
                var ops = 0
                if ((bits and EPOLLIN != 0u || failing) && asked and (Ops.READ or Ops.ACCEPT) != 0) {
                    ops = ops or (asked and (Ops.READ or Ops.ACCEPT))
                }
                if ((bits and EPOLLOUT != 0u || failing) && asked and (Ops.WRITE or Ops.CONNECT) != 0) {
                    ops = ops or (asked and (Ops.WRITE or Ops.CONNECT))
                }
                if (ops == 0) continue
                seen = seen or ops
                ready.add(index, ops)
            }
        }
        return when {
            seen and (Ops.READ or Ops.ACCEPT) != 0 -> WakeCause.Readable
            seen and (Ops.WRITE or Ops.CONNECT) != 0 -> WakeCause.Writable
            woken -> WakeCause.Woken
            until != NextDue.None -> WakeCause.Deadline
            else -> WakeCause.Woken
        }
    }

    /**
     * Waits [nanos] ([NO_END] without end): how many events, or the negative errno. A deadline has no timer of its own: the first one of the
     * loop is the wait's timeout. Where only the call that counts milliseconds is there, the time is rounded up, so a deadline is never early
     * and a wait before one never spins.
     */
    private fun waitFor(nanos: Long): Int {
        if (nanos > 0 && waits == WaitCall.Nanos) {
            val found = ditchoom_epoll_wait_nanos(epfd, events, EVENTS, nanos)
            // An old kernel has no such call, and a sandbox that does not know it answers EPERM: neither is an answer of the wait itself.
            if (found != -ENOSYS && found != -EPERM) return found
            waits = WaitCall.Millis
        }
        return ditchoom_epoll_wait_millis(epfd, events, EVENTS, wholeMillis(nanos))
    }

    private fun enter() {
        waking.incrementAndFetch().let { }
    }

    private fun leave() {
        waking.decrementAndFetch().let { }
    }

    /** Any thread. Makes the current or next [await] return. */
    actual override fun wake() {
        enter()
        try {
            if (closed.load() != 0) return
            wakes.wake()
        } finally {
            leave()
        }
    }

    /** Frees the poller once; a second close, and a wake after it, touch nothing. */
    actual override fun close() {
        if (!closed.compareAndSet(0, 1)) return
        // A thread inside wake() holds the descriptor open until it is out; one that comes after sees the poller closed.
        while (waking.load() != 0) Unit
        wakes.close()
        close(epfd)
        nativeHeap.free(events)
    }

    private companion object {
        const val EVENTS = 1024
        const val INITIAL_TOKENS = 64
        const val VACANT = -1
        val WAKE_TOKEN = ULong.MAX_VALUE
    }
}

internal actual fun newSeatPoller(): SeatPoller = SeatPoller()

private enum class WaitCall { Nanos, Millis }

/** A wait that only a ready descriptor or a wake ends. */
internal const val NO_END = -1L

/** [nanos] for the wait that counts whole milliseconds: rounded up, at most what it can hold; -1, its own word for no end, for [NO_END]. */
internal fun wholeMillis(nanos: Long): Int =
    if (nanos < 0) {
        -1
    } else {
        val whole = nanos / NANOS_PER_MILLI + if (nanos % NANOS_PER_MILLI == 0L) 0L else 1L
        minOf(whole, Int.MAX_VALUE.toLong()).toInt()
    }

private const val NANOS_PER_MILLI = 1_000_000L

/** The eventfd of one poller. */
internal fun openWakeDescriptor(): WakeDescriptor {
    val fd = eventfd(0.convert(), EFD_NONBLOCK or EFD_CLOEXEC)
    if (fd < 0) throw EpollFailure(errno, "eventfd failed: errno=$errno")
    return WakeDescriptor(fd)
}
