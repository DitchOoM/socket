@file:OptIn(InternalIoApi::class)

package com.ditchoom.udp

import com.ditchoom.io.InternalIoApi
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

/** The `qn_poller_*` calls, whichever binding carries them. */
internal interface QnetPollerCalls {
    fun open(capacity: Int): Long

    fun add(
        poller: Long,
        fd: Int,
        token: Int,
    ): Int

    fun modify(
        poller: Long,
        fd: Int,
        token: Int,
        watch: Int,
    ): Int

    fun remove(
        poller: Long,
        fd: Int,
    ): Int

    fun wait(
        poller: Long,
        mode: Int,
        nanos: Long,
    ): Int

    fun readyAt(
        poller: Long,
        index: Int,
    ): Int

    fun wake(poller: Long): Int

    fun close(poller: Long)
}

/** The system refused the poller, or a socket on it: [code] is qnet's (`QN_E*`). */
internal class PollerRefused(
    val code: Int,
) : IllegalStateException("the poller refused with code $code")

/**
 * kqueue or epoll over the links' descriptors, for a loop of many of them: a wait costs what is ready and not what is watched, and makes
 * no object. Waits are level-triggered, as a selector's. The poller is freed once, by whoever is last inside it: a [wake] from another
 * thread never meets one that is gone.
 */
@LoopOnly
internal class QnetPoller(
    private val calls: QnetPollerCalls,
) : Poller {
    private val poller: Long = opened(calls.open(CAPACITY))
    private val handoff = LastOutHandoff()
    private val holders = DescriptorHolders()
    private var descriptors = IntArray(CAPACITY) { UNWATCHED }

    override fun add(
        socket: SocketRef,
        token: Int,
    ): PollerAnswer {
        val polled = socket.pollHandle()
        if (polled !is PollHandle.Descriptor) return PollerAnswer.Taken
        val result = calls.add(poller, polled.fd, token)
        if (result < 0) return PollerAnswer.Refused(PollerRefused(-result))
        if (token >= descriptors.size) grow(token)
        descriptors[token] = polled.fd
        holders.hold(polled.fd, token)
        return PollerAnswer.Taken
    }

    override fun remove(token: Int) {
        if (token >= descriptors.size || descriptors[token] == UNWATCHED) return
        val fd = descriptors[token]
        // A descriptor the system let go of already is as good as removed, and its number may be another link's by now.
        if (holders.holds(fd, token)) calls.remove(poller, fd)
        holders.release(fd, token)
        descriptors[token] = UNWATCHED
    }

    override fun interest(
        token: Int,
        write: WriteInterest,
    ): PollerAnswer {
        if (token >= descriptors.size || descriptors[token] == UNWATCHED) return PollerAnswer.Taken
        if (!holders.holds(descriptors[token], token)) return PollerAnswer.Refused(PollerRefused(Qn.EBADF))
        val watch =
            when (write) {
                WriteInterest.None -> Qn.WATCH_READ
                WriteInterest.Wanted -> Qn.WATCH_BOTH
                WriteInterest.Alone -> Qn.WATCH_WRITE
            }
        val result = calls.modify(poller, descriptors[token], token, watch)
        return if (result < 0) PollerAnswer.Refused(PollerRefused(-result)) else PollerAnswer.Taken
    }

    override fun await(
        until: NextDue,
        ready: ReadyTokens,
        now: Nanos,
    ): WakeCause {
        ready.clear()
        val result =
            accepted(
                until.fold(
                    none = { calls.wait(poller, WAIT_FOREVER, 0L) },
                    due = { due ->
                        val nanos = due - now.value
                        if (nanos <= 0) calls.wait(poller, WAIT_NOW, 0L) else calls.wait(poller, WAIT_TIMED, nanos)
                    },
                ),
            )
        var bits = 0
        for (i in 0 until (result ushr 1)) {
            val entry = calls.readyAt(poller, i)
            bits = bits or (entry and READY_BITS)
            ready.add(entry ushr TOKEN_SHIFT)
        }
        return when {
            bits and READABLE != 0 -> WakeCause.Readable
            bits != 0 -> WakeCause.Writable
            result and WOKEN != 0 -> WakeCause.Woken
            else -> WakeCause.Deadline
        }
    }

    override fun wake() {
        if (handoff.enter() === LastOutHandoff.Admission.Refused) return
        calls.wake(poller)
        leave()
    }

    override fun close() {
        if (handoff.close() === LastOutHandoff.Closing.Admitted) leave()
    }

    private fun leave() {
        if (handoff.exit() === LastOutHandoff.Departure.LastOut) calls.close(poller)
    }

    private fun grow(token: Int) {
        val size = descriptors.size
        descriptors = IntArray(maxOf(size * 2, token + 1)) { if (it < size) descriptors[it] else UNWATCHED }
    }

    private fun accepted(result: Int): Int = if (result < 0) throw PollerRefused(-result) else result

    // A refusal is a small negated code; an address may read as negative (Android tags the top byte of its heap pointers).
    private fun opened(address: Long): Long = if (address < 0 && -address <= MAX_CODE) throw PollerRefused((-address).toInt()) else address

    private companion object {
        /** The entries one wait may answer; what is ready beyond them shows up in the next. */
        const val CAPACITY = 256
        const val UNWATCHED = -1
        const val MAX_CODE = 4095L
        const val WAIT_FOREVER = 0
        const val WAIT_TIMED = 1
        const val WAIT_NOW = 2
        const val READABLE = 1
        const val READY_BITS = 3
        const val TOKEN_SHIFT = 2
        const val WOKEN = 1
    }
}
