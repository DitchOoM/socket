@file:OptIn(InternalIoApi::class, InternalDatagramLoopApi::class, InternalQnetApi::class)

package com.ditchoom.udp

import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.datagram.DatagramLink
import com.ditchoom.io.datagram.LinkWaits
import com.ditchoom.io.loop.LoopOnly
import com.ditchoom.io.loop.Nanos
import com.ditchoom.io.loop.NextDue
import com.ditchoom.io.loop.Ops
import com.ditchoom.io.loop.Poller
import com.ditchoom.io.loop.PollerAnswer
import com.ditchoom.io.loop.ReadyTokens
import com.ditchoom.io.loop.SeatKey
import com.ditchoom.io.loop.SeatStanding
import com.ditchoom.io.loop.SelectorPoller
import com.ditchoom.io.loop.SocketRef
import com.ditchoom.io.loop.WakeCause
import com.ditchoom.io.loop.WriteInterest
import com.ditchoom.io.loop.selectedKeysOfThisRuntime
import com.ditchoom.transport.datagram.close
import com.ditchoom.udp.natives.InternalQnetApi
import com.ditchoom.udp.natives.QnetCalls
import com.ditchoom.udp.natives.qnetCallsOfThisRuntime
import java.nio.channels.CancelledKeyException
import java.nio.channels.ClosedChannelException
import java.util.function.IntSupplier

internal fun waitingFor(engine: DatagramEngine): LoopWaiting =
    when (engine.linksWaitBy) {
        LinksWaitBy.Descriptor -> DescriptorWaiting(QnetPoller(BoundPollerCalls(qnetCallsOfThisRuntime())))
        LinksWaitBy.Channel -> ChannelWaiting(ChannelPoller(SelectorPoller(selectedKeysOfThisRuntime())))
    }

private class DescriptorWaiting(
    override val poller: Poller,
) : LoopWaiting {
    override fun refOf(link: DatagramLink): SeatRef =
        when (val waits = link.waits) {
            is LinkWaits.Readiness -> SeatRef.Polled(SocketRef(IntSupplier { waits.fd }))
            is LinkWaits.Callbacks -> SeatRef.CallsBack(waits)
            is LinkWaits.Channel, LinkWaits.Completions -> SeatRef.NotHere
        }
}

private class ChannelWaiting(
    override val poller: Poller,
) : LoopWaiting {
    override fun refOf(link: DatagramLink): SeatRef =
        when (val waits = link.waits) {
            is LinkWaits.Channel -> SeatRef.Polled(SocketRef(waits.channel.channel()))
            is LinkWaits.Callbacks -> SeatRef.CallsBack(waits)
            is LinkWaits.Readiness, LinkWaits.Completions -> SeatRef.NotHere
        }
}

/** A selector over many links' channels: each keeps its key by token, so its interest changes and its seat ends without a search. */
@LoopOnly
private class ChannelPoller(
    private val selector: SelectorPoller,
) : Poller {
    private val keys = HashMap<Int, SeatKey>()
    private val passedOver = ReadyTokens(ONE)

    override fun add(
        socket: SocketRef,
        token: Int,
    ): PollerAnswer {
        try {
            keys[token] = selector.seat(socket, Ops.READ, token)
        } catch (closed: ClosedChannelException) {
            return PollerAnswer.Refused(closed)
        } catch (cancelled: CancelledKeyException) {
            return PollerAnswer.Refused(cancelled)
        }
        return PollerAnswer.Taken
    }

    override fun remove(token: Int) {
        val key = keys.remove(token) ?: return
        selector.unseat(key)
        // The JDK closes a channel's descriptor only once its key is deregistered, in a select: done now, so its port is free at once and a
        // socket re-opened on it can bind it. What is ready meanwhile is ready in the next wait too.
        selector.await(NextDue.at(0L), passedOver, Nanos(0L))
    }

    override fun interest(
        token: Int,
        write: WriteInterest,
    ): PollerAnswer {
        val key = keys[token] ?: return PollerAnswer.Taken
        // A channel closed under the loop has a key that takes no interest any more; its link says so when it is next used.
        if (key.standing() != SeatStanding.Seated) return PollerAnswer.Taken
        val wanted =
            when (write) {
                WriteInterest.None -> Ops.READ
                WriteInterest.Wanted -> Ops.READ or Ops.WRITE
                WriteInterest.Alone -> Ops.WRITE
            }
        try {
            key.interest = wanted
        } catch (cancelled: CancelledKeyException) {
            return PollerAnswer.Refused(cancelled)
        }
        return PollerAnswer.Taken
    }

    override fun await(
        until: NextDue,
        ready: ReadyTokens,
        now: Nanos,
    ): WakeCause = selector.await(until, ready, now)

    override fun wake() = selector.wake()

    override fun close() = selector.close()

    private companion object {
        const val ONE = 1
    }
}

private class BoundPollerCalls(
    private val calls: QnetCalls,
) : QnetPollerCalls {
    override fun open(capacity: Int): Long = calls.pollerOpen(capacity)

    override fun add(
        poller: Long,
        fd: Int,
        token: Int,
    ): Int = calls.pollerAdd(poller, fd, token)

    override fun modify(
        poller: Long,
        fd: Int,
        token: Int,
        watch: Int,
    ): Int = calls.pollerModify(poller, fd, token, watch)

    override fun remove(
        poller: Long,
        fd: Int,
    ): Int = calls.pollerRemove(poller, fd)

    override fun wait(
        poller: Long,
        mode: Int,
        nanos: Long,
    ): Int = calls.pollerWait(poller, mode, nanos)

    override fun readyAt(
        poller: Long,
        index: Int,
    ): Int = calls.pollerReadyAt(poller, index)

    override fun wake(poller: Long): Int = calls.pollerWake(poller)

    override fun close(poller: Long) = calls.pollerClose(poller)
}

/** A platform thread, never a virtual one: the loop blocks in its poller. A daemon, so a loop never keeps a process alive. */
internal fun startLoopThread(
    name: String,
    body: () -> Unit,
) = Thread(body, name).apply { isDaemon = true }.start()
