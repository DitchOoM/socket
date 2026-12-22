@file:OptIn(ExperimentalForeignApi::class)

package com.ditchoom.io.loop

import com.ditchoom.io.InternalIoApi
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.ULongVar
import kotlinx.cinterop.alloc
import kotlinx.cinterop.allocArray
import kotlinx.cinterop.convert
import kotlinx.cinterop.free
import kotlinx.cinterop.get
import kotlinx.cinterop.nativeHeap
import kotlinx.cinterop.ptr
import kotlinx.cinterop.set
import kotlinx.cinterop.value
import platform.linux.EFD_CLOEXEC
import platform.linux.EFD_NONBLOCK
import platform.linux.EPOLLERR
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
import platform.linux.epoll_wait
import platform.linux.eventfd
import platform.posix.EINTR
import platform.posix.close
import platform.posix.errno
import platform.posix.read
import platform.posix.write
import kotlin.concurrent.atomics.AtomicInt
import kotlin.concurrent.atomics.decrementAndFetch
import kotlin.concurrent.atomics.incrementAndFetch

/** What the kernel refused when the poller was made: [errno] says what. */
internal class EpollFailure(
    val errno: Int,
    message: String,
) : RuntimeException(message)

/** An epoll descriptor's registration on a [SeatPoller]. Loop thread only. */
@InternalIoApi
actual class SeatKey internal constructor(
    private val seating: Seating,
    internal val token: Int,
    internal val fd: Int,
) {
    /** Whether the descriptor is on a poller: a key made for a socket that was not seated is not. */
    internal sealed interface Seating {
        data object Unseated : Seating

        class On(
            val poller: SeatPoller,
        ) : Seating
    }

    internal var live = seating is Seating.On
    private var wanted = 0

    internal constructor(poller: SeatPoller, token: Int, fd: Int, interest: Int) : this(Seating.On(poller), token, fd) {
        wanted = interest
    }

    /** False once the socket was unseated, or the kernel no longer has it (it was closed). */
    actual fun isValid(): Boolean = live

    actual var interest: Int
        get() = wanted
        set(value) {
            if (!live || value == wanted) return
            val on = seating
            if (on !is Seating.On) return
            if (on.poller.rearm(this, wanted, value)) wanted = value else live = false
        }

    internal fun end() {
        live = false
    }
}

/**
 * The Linux seat poller: one epoll instance, level-triggered like the JDK's selector, and an eventfd another thread writes to
 * end a wait. A socket is a descriptor ([PollHandle.Descriptor]); its token rides in the event, so a ready event names its
 * seat with no lookup and no allocation. The ready events land in one array made when the poller is.
 *
 * [Ops] map as the JDK's do: `READ` and `ACCEPT` are `EPOLLIN`, `WRITE` and `CONNECT` are `EPOLLOUT`; an error or hang-up is
 * reported as every op the socket asked for, so the owner's next read or write meets it. An interest of none takes the
 * descriptor out of the epoll set (epoll reports an error or hang-up whatever the mask says, which a selector does not).
 *
 * A socket the OS no longer has (closed under the loop) is dropped by the kernel itself; its seat's next interest change
 * finds that and the key reads invalid.
 */
@LoopOnly
internal actual class SeatPoller : Poller {
    private val epfd: Int
    private val wakefd: Int
    private val events = nativeHeap.allocArray<epoll_event>(EVENTS + 1)

    // Read by the loop to drain the eventfd; and the constant one that every waker writes, which nothing ever changes.
    private val drained = nativeHeap.alloc<ULongVar>()
    private val one = nativeHeap.alloc<ULongVar>().also { it.value = 1uL }

    // Per token: the descriptor and the Ops the socket asked for; fd -1 is a vacant token.
    private var fds = IntArray(INITIAL_TOKENS) { VACANT }
    private var interests = IntArray(INITIAL_TOKENS)

    // Per descriptor number: the token that holds it now; -1 is a number no seat holds. A descriptor the OS closed under the loop leaves
    // the kernel's set by itself, and the process may give its number to another socket that is seated: a stale key's next change, or
    // its unseat, must not reach the socket that holds the number now, so every change to the kernel's set first asks who holds it.
    private var holders = IntArray(INITIAL_DESCRIPTORS) { VACANT }

    private fun holderOf(fd: Int): Int = if (fd in holders.indices) holders[fd] else VACANT

    private fun hold(
        fd: Int,
        token: Int,
    ) {
        if (fd >= holders.size) {
            var size = holders.size
            while (size <= fd) size *= 2
            val old = holders
            holders = IntArray(size) { if (it < old.size) old[it] else VACANT }
        }
        holders[fd] = token
    }

    private fun release(
        fd: Int,
        token: Int,
    ) {
        if (holderOf(fd) == token) holders[fd] = VACANT
    }

    // The state of a poller shared with the threads that wake it: whoever writes the eventfd is counted in, and close waits them out.
    private val closed = AtomicInt(0)
    private val waking = AtomicInt(0)

    init {
        val created = epoll_create1(EPOLL_CLOEXEC)
        if (created < 0) throw EpollFailure(errno, "epoll_create1 failed: errno=$errno")
        epfd = created
        val wake = eventfd(0.convert(), EFD_NONBLOCK or EFD_CLOEXEC)
        if (wake < 0) {
            val failed = errno
            close(epfd)
            throw EpollFailure(failed, "eventfd failed: errno=$failed")
        }
        wakefd = wake
        val registered =
            ctl(EPOLL_CTL_ADD, wakefd, EPOLLIN, WAKE_TOKEN)
        if (registered < 0) {
            val failed = errno
            close(wakefd)
            close(epfd)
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

    private fun maskOf(interest: Int): UInt {
        var mask = 0u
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
        hold(fd, token)
    }

    /** Seats [socket] for [ops], reported as [token]; a socket the OS refuses (closed, or not a descriptor) takes no token. */
    actual fun seat(
        socket: SocketRef,
        ops: Int,
        token: Int,
    ): SeatKey {
        val fd =
            when (val handle = socket.pollHandle()) {
                is PollHandle.Descriptor -> handle.fd
                PollHandle.NotPolled -> return SeatKey(SeatKey.Seating.Unseated, token, VACANT)
            }
        if (ops != 0 && ctl(EPOLL_CTL_ADD, fd, maskOf(ops), token.toULong()) < 0) return SeatKey(SeatKey.Seating.Unseated, token, VACANT)
        store(token, fd, ops)
        return SeatKey(this, token, fd, ops)
    }

    /** Ends [key]'s seat and returns the token it was reported as. */
    actual fun unseat(key: SeatKey): Int {
        if (key.live) {
            if (interests[key.token] != 0 && holderOf(key.fd) == key.token) ctl(EPOLL_CTL_DEL, key.fd, 0u, 0uL)
            release(key.fd, key.token)
            key.end()
        }
        if (key.token < fds.size) fds[key.token] = VACANT
        return key.token
    }

    /** Moves [key] from the ops [from] to [to]; false when the kernel no longer has the descriptor. */
    internal fun rearm(
        key: SeatKey,
        from: Int,
        to: Int,
    ): Boolean {
        // The number was closed and given to another seat: this key's socket is gone, whatever the kernel would answer for the number.
        if (holderOf(key.fd) != key.token) return false
        val done =
            when {
                to == 0 -> ctl(EPOLL_CTL_DEL, key.fd, 0u, 0uL)
                from == 0 -> ctl(EPOLL_CTL_ADD, key.fd, maskOf(to), key.token.toULong())
                else -> ctl(EPOLL_CTL_MOD, key.fd, maskOf(to), key.token.toULong())
            }
        if (done < 0 && to != 0) return false
        interests[key.token] = to
        return true
    }

    actual override fun add(
        socket: SocketRef,
        token: Int,
    ) {
        seat(socket, Ops.READ, token)
    }

    actual override fun remove(token: Int) {
        if (token >= fds.size || fds[token] == VACANT) return
        if (interests[token] != 0 && holderOf(fds[token]) == token) ctl(EPOLL_CTL_DEL, fds[token], 0u, 0uL)
        release(fds[token], token)
        fds[token] = VACANT
    }

    actual override fun interest(
        token: Int,
        write: WriteInterest,
    ) {
        if (token >= fds.size || fds[token] == VACANT || holderOf(fds[token]) != token) return
        val wanted =
            when (write) {
                WriteInterest.None -> Ops.READ
                WriteInterest.Wanted -> Ops.READ or Ops.WRITE
                WriteInterest.Alone -> Ops.WRITE
            }
        val from = interests[token]
        if (from == wanted) return
        val done =
            if (from ==
                0
            ) {
                ctl(EPOLL_CTL_ADD, fds[token], maskOf(wanted), token.toULong())
            } else {
                ctl(EPOLL_CTL_MOD, fds[token], maskOf(wanted), token.toULong())
            }
        if (done >= 0) interests[token] = wanted
    }

    actual override fun await(
        until: NextDue,
        ready: ReadyTokens,
        now: Nanos,
    ): WakeCause {
        ready.clear()
        val timeout =
            until.fold(
                none = { -1 },
                due = { due ->
                    val nanos = due - now.value
                    // Whole milliseconds, rounded up: a deadline is never early.
                    if (nanos <= 0) 0 else minOf((nanos + NANOS_PER_MILLI - 1) / NANOS_PER_MILLI, MAX_WAIT_MILLIS).toInt()
                },
            )
        val found = epoll_wait(epfd, events, EVENTS, timeout)
        var seen = 0
        var woken = false
        if (found < 0) {
            // A signal ended the wait: nothing is ready, and the loop looks again. Anything else is the kernel refusing the poller.
            val failed = errno
            if (failed != EINTR) throw EpollFailure(failed, "epoll_wait failed: errno=$failed")
        } else {
            for (i in 0 until found) {
                val event = events[i]
                val token = event.data.u64
                if (token == WAKE_TOKEN) {
                    drainWake()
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

    private fun drainWake() {
        read(wakefd, drained.ptr, 8.convert())
    }

    private fun enter() {
        waking.incrementAndFetch()
    }

    private fun leave() {
        waking.decrementAndFetch()
    }

    /** Any thread. Makes the current or next [await] return. */
    actual override fun wake() {
        enter()
        try {
            if (closed.load() != 0) return
            write(wakefd, one.ptr, 8.convert())
        } finally {
            leave()
        }
    }

    /** Frees the poller once; a second close, and a wake after it, touch nothing. */
    actual override fun close() {
        if (!closed.compareAndSet(0, 1)) return
        // A thread inside wake() holds the descriptor open until it is out; one that comes after sees the poller closed.
        while (waking.load() != 0) Unit
        close(wakefd)
        close(epfd)
        nativeHeap.free(events)
        nativeHeap.free(drained)
        nativeHeap.free(one)
    }

    private companion object {
        const val EVENTS = 1024
        const val INITIAL_TOKENS = 64
        const val INITIAL_DESCRIPTORS = 256
        const val VACANT = -1
        const val NANOS_PER_MILLI = 1_000_000L
        const val MAX_WAIT_MILLIS = 0x7fffffffL
        val WAKE_TOKEN = ULong.MAX_VALUE
    }
}

internal actual fun newSeatPoller(): SeatPoller = SeatPoller()
