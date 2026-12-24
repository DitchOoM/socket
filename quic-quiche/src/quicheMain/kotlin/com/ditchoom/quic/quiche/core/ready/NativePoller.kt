package com.ditchoom.quic.quiche.core.ready

import com.ditchoom.io.loop.DescriptorHolders
import com.ditchoom.io.loop.LoopOnly
import com.ditchoom.io.loop.Nanos
import com.ditchoom.io.loop.NextDue
import com.ditchoom.io.loop.PollHandle
import com.ditchoom.io.loop.Poller
import com.ditchoom.io.loop.PollerAnswer
import com.ditchoom.io.loop.ReadyTokens
import com.ditchoom.io.loop.SocketRef
import com.ditchoom.io.loop.WakeCause
import com.ditchoom.io.loop.WriteInterest
import com.ditchoom.io.loop.pollHandle
import com.ditchoom.quic.quiche.NativeSocketRefusal
import com.ditchoom.quic.quiche.NetShim
import com.ditchoom.quic.quiche.SocketRefusal
import com.ditchoom.quic.quiche.checkedWait
import com.ditchoom.quic.quiche.checkedWake

/** What opening a [NativePoller] did. */
internal sealed interface PollerOpened {
    class Opened(
        val poller: NativePoller,
    ) : PollerOpened

    class Refused(
        val refusal: SocketRefusal,
    ) : PollerOpened
}

/**
 * The [NetStack.Native] poller: kqueue or epoll in `qnet`, over the loop's own descriptors. A token is the loop's
 * index of the socket; the wait writes ready tokens into native memory the poller owns and reads them back as ints, so
 * nothing is boxed or allocated per wait, whatever the descriptors' numbers. Waits are level-triggered, as a selector's.
 * Every call goes through one [NativeHandle]: the poller is freed once, and no call, a wake from another thread
 * included, reaches it after it is freed.
 */
@LoopOnly
internal class NativePoller private constructor(
    private val shim: NetShim,
    raw: Long,
) : Poller {
    private val handle = NativeHandle(raw) { shim.pollerClose(it) }
    private val holders = DescriptorHolders()
    private var fds = IntArray(INITIAL_SOCKETS)
    private var watched = IntArray(INITIAL_SOCKETS)

    override fun add(
        socket: SocketRef,
        token: Int,
    ): PollerAnswer {
        val fd =
            when (val polled = socket.pollHandle()) {
                is PollHandle.Descriptor -> polled.fd
                // Its readiness arrives by completion, or through the JDK stack's selector: nothing to watch here.
                is PollHandle.NotPolled -> return PollerAnswer.Taken
            }
        val result = handle.use({ shim.pollerAdd(it, fd, token) }, { return PollerAnswer.Taken })
        if (result < 0) return refused(SocketRefusal.of(-result))
        grow(token)
        fds[token] = fd
        watched[token] = WATCHED
        holders.hold(fd, token)
        return PollerAnswer.Taken
    }

    override fun remove(token: Int) {
        if (token >= watched.size || watched[token] != WATCHED) return
        watched[token] = UNWATCHED
        val fd = fds[token]
        // The socket may be closed already, and its descriptor's number another socket's by now: that one stays watched.
        if (holders.holds(fd, token)) handle.use({ shim.pollerRemove(it, fd) }, { })
        holders.release(fd, token)
    }

    override fun interest(
        token: Int,
        write: WriteInterest,
    ): PollerAnswer {
        if (token >= watched.size || watched[token] != WATCHED) return PollerAnswer.Taken
        if (!holders.holds(fds[token], token)) return refused(SocketRefusal.EBadF)
        val watch =
            when (write) {
                WriteInterest.None -> WATCH_READ
                WriteInterest.Wanted -> WATCH_BOTH
                WriteInterest.Alone -> WATCH_WRITE
            }
        val result = handle.use({ shim.pollerModify(it, fds[token], token, watch) }, { return PollerAnswer.Taken })
        return if (result < 0) refused(SocketRefusal.of(-result)) else PollerAnswer.Taken
    }

    private fun refused(why: SocketRefusal) = PollerAnswer.Refused(NativeSocketRefusal(why))

    override fun await(
        until: NextDue,
        ready: ReadyTokens,
        now: Nanos,
    ): WakeCause {
        ready.clear()
        return handle.use({ waitOn(it, until, ready, now) }, { WakeCause.Woken })
    }

    private fun waitOn(
        poller: Long,
        until: NextDue,
        ready: ReadyTokens,
        now: Nanos,
    ): WakeCause {
        val result =
            until.fold(
                none = { shim.checkedWait(poller, WAIT_FOREVER, 0L) },
                due = { due ->
                    val nanos = due - now.value
                    if (nanos <= 0) shim.checkedWait(poller, WAIT_NOW, 0L) else shim.checkedWait(poller, WAIT_TIMED, nanos)
                },
            )
        var bits = 0
        for (i in 0 until (result ushr 1)) {
            val entry = shim.pollerReadyAt(poller, i)
            bits = bits or (entry and READY_BITS)
            ready.add(entry ushr 2)
        }
        return when {
            bits and READABLE != 0 -> WakeCause.Readable
            bits and WRITABLE != 0 -> WakeCause.Writable
            result and WOKEN != 0 -> WakeCause.Woken
            else -> WakeCause.Deadline
        }
    }

    override fun wake() = handle.use({ shim.checkedWake(it) }, { })

    override fun close() {
        handle.close()
    }

    private fun grow(token: Int) {
        if (token < fds.size) return
        var size = fds.size
        while (size <= token) size *= 2
        fds = fds.copyOf(size)
        watched = watched.copyOf(size)
    }

    companion object {
        fun open(
            shim: NetShim,
            capacity: Int,
        ): PollerOpened {
            val handle = shim.pollerOpen(capacity)
            // A refusal is a small negated code; an address may be negative as a number (Android tags the top byte of
            // its heap pointers), so only the codes' range means refused.
            return if (handle < 0 && -handle <= MAX_CODE) {
                PollerOpened.Refused(SocketRefusal.of((-handle).toInt()))
            } else {
                PollerOpened.Opened(NativePoller(shim, handle))
            }
        }

        private const val INITIAL_SOCKETS = 8
        private const val MAX_CODE = 4095L
        private const val UNWATCHED = 0
        private const val WATCHED = 1
        private const val WAIT_FOREVER = 0
        private const val WAIT_TIMED = 1
        private const val WAIT_NOW = 2
        private const val READABLE = 1
        private const val WRITABLE = 2
        private const val READY_BITS = 3

        /** `QN_WATCH_*`. */
        private const val WATCH_READ = 0
        private const val WATCH_BOTH = 1
        private const val WATCH_WRITE = 2
        private const val WOKEN = 1
    }
}
