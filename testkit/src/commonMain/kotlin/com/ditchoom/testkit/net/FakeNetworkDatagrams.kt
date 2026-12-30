@file:OptIn(ExperimentalAtomicApi::class, InternalIoApi::class)

package com.ditchoom.testkit.net

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.Unclaimed
import com.ditchoom.network.NetworkState
import com.ditchoom.testkit.fault.ImpairmentEngine
import com.ditchoom.testkit.fault.UnitDecision
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlin.concurrent.atomics.AtomicInt
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.concurrent.atomics.incrementAndFetch
import kotlin.time.Duration

/** A datagram that arrived: who sent it ([fromHost], [fromPort]) and what it carried, [payload], for the receiver to keep. */
class FakeDatagram internal constructor(
    val fromHost: String,
    val fromPort: Int,
    val payload: ReadBuffer,
)

/**
 * A datagram socket bound on a host of the [FakeNetwork], for a protocol of your own that is told where to send and what arrived. The library's
 * `openUdp`, `bindUdp` and QUIC do not run over it: they have the system's sockets. A datagram crosses the path
 * as it is: after its one-way delay, dropped, delayed more, reordered, duplicated or corrupted as the [FaultSchedule]
 * says, and lost when the network is [FakeNetwork.offline] or [FakeNetwork.partition]ed, as on a real one. No error ever
 * tells the sender.
 */
class FakeDatagramPort internal constructor(
    private val net: FakeNetwork,
    val host: String,
    val port: Int,
    private val arrivals: Unclaimed<FakeDatagram>,
) {
    private val shaping = AtomicReference(Shaping(net.path(), ImpairmentEngine(net.path().faults)))

    /** Sends a copy of [payload] (its position is left as it was) to [toHost], a host's name or its [FakeNetwork.addressOf], at [toPort]. */
    fun send(
        payload: ReadBuffer,
        toHost: String,
        toPort: Int,
    ) {
        val copy = copyOf(payload)
        val path = net.path()
        val engine = engineFor(path)
        net.datagrams.sent.incrementAndFetch()
        if (net.isPartitioned || net.monitor.state.value !is NetworkState.Up) {
            net.datagrams.lost.incrementAndFetch()
            return
        }
        when (val fate = engine.decide()) {
            UnitDecision.Dropped -> net.datagrams.lost.incrementAndFetch()
            is UnitDecision.Delivered ->
                for ((index, delivery) in fate.copies.withIndex()) {
                    val bytes = if (index == 0) copy else copyOf(copy)
                    for (edit in delivery.edits) flip(bytes, edit.offset, edit.flipMask)
                    arrive(bytes, net.nameOf(toHost), toPort, path.oneWay + delivery.afterDelay)
                }
        }
    }

    /** The next datagram to arrive; waits for one. Ends with a cancellation once the port is closed. */
    suspend fun receive(): FakeDatagram = arrivals.take()

    /** Unbinds the port: datagrams sent to it are lost, and a receive that waits ends. */
    fun close() {
        net.datagrams.unbind(host, port)
        arrivals.close()
    }

    private fun engineFor(path: Path): ImpairmentEngine {
        val current = shaping.load()
        if (current.path === path) return current.engine
        val next = Shaping(path, ImpairmentEngine(path.faults))
        shaping.store(next)
        return next.engine
    }

    private fun arrive(
        bytes: ReadBuffer,
        toHost: String,
        toPort: Int,
        after: Duration,
    ) {
        net.scope.launch {
            if (after > Duration.ZERO) delay(after)
            if (!net.isPartitioned && net.monitor.state.value is NetworkState.Up) {
                net.datagrams.deliver(toHost, toPort, FakeDatagram(host, port, bytes))
            } else {
                net.datagrams.lost.incrementAndFetch()
            }
        }
    }

    private class Shaping(
        val path: Path,
        val engine: ImpairmentEngine,
    )

    private fun copyOf(from: ReadBuffer): ReadBuffer {
        val at = from.position()
        val copy = BufferFactory.Default.allocate(from.remaining().bytes)
        copy.write(from)
        copy.resetForRead()
        from.position(at)
        return copy
    }

    private fun flip(
        bytes: ReadBuffer,
        offset: Int,
        mask: Int,
    ) {
        if (offset >= bytes.remaining()) return
        val at = bytes.position() + offset
        val was = bytes.get(at)
        val flipped = (was.toInt() xor mask).toByte()
        (bytes as com.ditchoom.buffer.WriteBuffer).set(at, flipped)
    }
}

/** The datagram ports of a [FakeNetwork], by host and port. */
internal class DatagramFabric(
    private val net: FakeNetwork,
) {
    private val bound = AtomicReference<Map<Address, Unclaimed<FakeDatagram>>>(emptyMap())
    val sent = AtomicInt(0)
    val lost = AtomicInt(0)

    fun bind(
        host: String,
        port: Int,
    ): FakeDatagramPort {
        val chosen = if (port <= 0) net.ephemeralPort() else port
        val arrivals = Unclaimed<FakeDatagram>()
        while (true) {
            val was = bound.load()
            require(Address(host, chosen) !in was) { "$host:$chosen is already bound on the fake network." }
            if (bound.compareAndSet(was, was + (Address(host, chosen) to arrivals))) break
        }
        return FakeDatagramPort(net, host, chosen, arrivals)
    }

    fun unbind(
        host: String,
        port: Int,
    ) = update(bound) { it - Address(host, port) }

    fun deliver(
        host: String,
        port: Int,
        datagram: FakeDatagram,
    ) {
        bound.load()[Address(host, port)]?.offer(datagram)
    }
}
