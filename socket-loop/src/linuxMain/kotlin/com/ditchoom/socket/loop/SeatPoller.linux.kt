package com.ditchoom.socket.loop

import com.ditchoom.socket.loop.edge.EpollSet
import com.ditchoom.socket.loop.edge.refuseClosed
import platform.linux.EPOLLERR
import platform.linux.EPOLLET
import platform.linux.EPOLLHUP
import platform.linux.EPOLLIN
import platform.linux.EPOLLOUT
import platform.linux.EPOLLRDHUP

/** A descriptor's registration with a [SeatPoller]. Loop thread only. */
@InternalSocketLoopApi
actual class SeatKey internal constructor(
    private val poller: SeatPoller,
    internal val socket: SocketRef,
    internal val fd: Int,
    internal val token: Int,
    ops: Int,
) {
    internal var seated = Seated.Yes

    /** The interest the kernel has; [interest] reaches it at the next wait. */
    internal var told = ops

    actual val isValid: Boolean get() = seated == Seated.Yes

    actual var interest: Int = ops
        set(value) {
            field = value
            poller.changed(this)
        }
}

internal enum class Seated { Yes, No }

/**
 * epoll over the loop's own sockets, an eventfd to wake it. Level-triggered, as NIO's selector is: the seat's interest
 * protocol is the JVM's and was model-checked against that (readiness stays until it is taken, so a reader that arms
 * late misses nothing), and a seat that leaves read interest on between waits costs no system call either way.
 *
 * Interest reaches the kernel at the next wait, once per seat, so a drop and a want in one pass cost nothing. A seat with
 * no interest is watched for one edge of error only: epoll reports a hang-up whatever the interest is, and
 * level-triggered that would spin the loop until somebody read the socket.
 *
 * A seat's descriptor is held ([SocketRef]) until it is unseated, so no number here is ever another socket's.
 */
@LoopOnly
@InternalSocketLoopApi
actual class SeatPoller : Poller {
    private val set = EpollSet()
    private val keys = ArrayList<SlotKey>()
    private val dirty = ArrayList<SeatKey>()
    private var life = Life.Open

    private sealed interface SlotKey {
        data object Vacant : SlotKey

        class Held(
            val key: SeatKey,
        ) : SlotKey
    }

    private enum class Life { Open, Closed }

    actual fun seat(
        socket: SocketRef,
        ops: Int,
        token: Int,
    ): SeatKey =
        when (val handle = socket.handle()) {
            is PollHandle.Descriptor -> {
                set.add(handle.fd, wanted(ops), token, socket.letGo)
                while (keys.size <= token) keys.add(SlotKey.Vacant)
                SeatKey(this, socket, handle.fd, token, ops).also { keys[token] = SlotKey.Held(it) }
            }
            PollHandle.NotPolled -> refuseClosed()
        }

    actual fun unseat(key: SeatKey): Int {
        if (key.seated == Seated.Yes) {
            key.seated = Seated.No
            keys[key.token] = SlotKey.Vacant
            // Out of the set before the number can be freed, so nothing found from now on was found on another socket.
            set.drop(key.fd)
            key.socket.letGo()
        }
        return key.token
    }

    internal fun changed(key: SeatKey) {
        dirty.add(key)
    }

    /** Seats its socket and keeps the key: for an owner that names the socket by its token alone. */
    actual override fun add(
        socket: SocketRef,
        token: Int,
    ) {
        seat(socket, Ops.READ, token)
    }

    actual override fun remove(token: Int) {
        when (val slot = slotOf(token)) {
            is SlotKey.Held -> unseat(slot.key)
            SlotKey.Vacant -> Unit
        }
    }

    actual override fun interest(
        token: Int,
        write: WriteInterest,
    ) {
        when (val slot = slotOf(token)) {
            is SlotKey.Held ->
                slot.key.interest =
                    when (write) {
                        WriteInterest.None -> Ops.READ
                        WriteInterest.Wanted -> Ops.READ or Ops.WRITE
                    }
            SlotKey.Vacant -> Unit
        }
    }

    private fun slotOf(token: Int): SlotKey = if (token < keys.size) keys[token] else SlotKey.Vacant

    actual override fun await(
        until: NextDue,
        ready: ReadyTokens,
        now: Nanos,
    ): WakeCause {
        ready.clear()
        tellInterest()
        // epoll counts whole milliseconds; a shorter wait rounds up, so a deadline is never early.
        val found = set.wait(until.fold(none = { FOREVER }, due = { due -> millis(due - now.value) }))
        var seen = 0
        for (i in 0 until found) {
            set.found(i) { token, events ->
                when (val slot = slotOf(token)) {
                    is SlotKey.Held -> {
                        val ops = opsOf(events) and slot.key.interest
                        seen = seen or ops
                        if (ops != 0) ready.add(token, ops)
                    }
                    SlotKey.Vacant -> Unit
                }
            }
        }
        return when {
            seen and (Ops.READ or Ops.ACCEPT) != 0 -> WakeCause.Readable
            seen and (Ops.WRITE or Ops.CONNECT) != 0 -> WakeCause.Writable
            until != NextDue.None -> WakeCause.Deadline
            else -> WakeCause.Woken
        }
    }

    private fun tellInterest() {
        for (i in dirty.indices) {
            val key = dirty[i]
            if (key.seated == Seated.No || key.told == key.interest) continue
            key.told = key.interest
            set.change(key.fd, wanted(key.interest), key.token)
        }
        dirty.clear()
    }

    actual override fun wake() = set.wake()

    actual override fun close() {
        if (life == Life.Closed) return
        life = Life.Closed
        for (slot in keys.toList()) {
            when (slot) {
                is SlotKey.Held -> unseat(slot.key)
                SlotKey.Vacant -> Unit
            }
        }
        set.close()
    }

    private companion object {
        const val FOREVER = -1
        const val NANOS_PER_MILLI = 1_000_000L

        val IN = EPOLLIN.toUInt() or EPOLLRDHUP.toUInt()
        val OUT = EPOLLOUT.toUInt()
        val BROKEN = EPOLLERR.toUInt() or EPOLLHUP.toUInt()
        val ERROR_EDGE = EPOLLET.toUInt()

        fun wanted(ops: Int): UInt {
            var wanted = 0u
            if (ops and (Ops.READ or Ops.ACCEPT) != 0) wanted = wanted or IN
            if (ops and (Ops.WRITE or Ops.CONNECT) != 0) wanted = wanted or OUT
            return if (wanted == 0u) ERROR_EDGE else wanted
        }

        /** A broken socket is ready for everything: whoever tries it learns how. */
        fun opsOf(events: UInt): Int {
            var ops = 0
            if (events and (IN or BROKEN) != 0u) ops = ops or Ops.READ or Ops.ACCEPT
            if (events and (OUT or BROKEN) != 0u) ops = ops or Ops.WRITE or Ops.CONNECT
            return ops
        }

        fun millis(nanos: Long): Int =
            if (nanos <= 0) 0 else ((nanos + NANOS_PER_MILLI - 1) / NANOS_PER_MILLI).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
    }
}
