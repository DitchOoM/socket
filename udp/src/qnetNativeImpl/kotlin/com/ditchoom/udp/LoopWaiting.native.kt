@file:Suppress("ktlint:standard:backing-property-naming") // `val _ =` drops an answer on purpose
@file:OptIn(ExperimentalForeignApi::class, InternalIoApi::class, InternalDatagramLoopApi::class, ObsoleteWorkersApi::class)

package com.ditchoom.udp

import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.datagram.DatagramLink
import com.ditchoom.io.datagram.LinkWaits
import com.ditchoom.io.loop.PollHandle
import com.ditchoom.io.loop.Poller
import com.ditchoom.io.loop.socketRefOf
import com.ditchoom.udp.qnet.qn_poller_add
import com.ditchoom.udp.qnet.qn_poller_close
import com.ditchoom.udp.qnet.qn_poller_modify
import com.ditchoom.udp.qnet.qn_poller_open
import com.ditchoom.udp.qnet.qn_poller_ready_at
import com.ditchoom.udp.qnet.qn_poller_remove
import com.ditchoom.udp.qnet.qn_poller_wait
import com.ditchoom.udp.qnet.qn_poller_wake
import kotlinx.cinterop.ExperimentalForeignApi
import kotlin.native.concurrent.ObsoleteWorkersApi
import kotlin.native.concurrent.Worker

/** Every native engine's sockets are descriptors; there is no channel to wait for. */
internal fun waitingFor(engine: DatagramEngine): LoopWaiting =
    when (engine.linksWaitBy) {
        LinksWaitBy.Descriptor, LinksWaitBy.Channel -> DescriptorWaiting(QnetPoller(LinkedPollerCalls))
    }

private class DescriptorWaiting(
    override val poller: Poller,
) : LoopWaiting {
    override fun refOf(link: DatagramLink): SeatRef =
        when (val waits = link.waits) {
            is LinkWaits.Readiness -> {
                val at = PollHandle.Descriptor(waits.fd)
                SeatRef.Polled(socketRefOf { at })
            }
            is LinkWaits.Callbacks -> SeatRef.CallsBack(waits)
            is LinkWaits.Channel, LinkWaits.Completions -> SeatRef.NotHere
        }
}

private object LinkedPollerCalls : QnetPollerCalls {
    override fun open(capacity: Int): Long = qn_poller_open(capacity)

    override fun add(
        poller: Long,
        fd: Int,
        token: Int,
    ): Int = qn_poller_add(poller, fd, token)

    override fun modify(
        poller: Long,
        fd: Int,
        token: Int,
        watch: Int,
    ): Int = qn_poller_modify(poller, fd, token, watch)

    override fun remove(
        poller: Long,
        fd: Int,
    ): Int = qn_poller_remove(poller, fd)

    override fun wait(
        poller: Long,
        mode: Int,
        nanos: Long,
    ): Int = qn_poller_wait(poller, mode, nanos)

    override fun readyAt(
        poller: Long,
        index: Int,
    ): Int = qn_poller_ready_at(poller, index)

    override fun wake(poller: Long): Int = qn_poller_wake(poller)

    override fun close(poller: Long) = qn_poller_close(poller)
}

/** A worker is a platform thread of its own; it ends with the loop. */
internal fun startLoopThread(
    name: String,
    body: () -> Unit,
) {
    // drained: each of the loop's passes is a turn (PollingDriver)
    val worker = Worker.start(name = name)
    worker.executeAfter(0L) {
        body()
        val _ = worker.requestTermination(processScheduledJobs = false)
    }
}
