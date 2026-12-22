package com.ditchoom.udp

import com.ditchoom.address.IpAddress
import com.ditchoom.address.Port
import com.ditchoom.address.SocketAddress
import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.io.datagram.DatagramHandler
import com.ditchoom.io.datagram.DatagramLender
import com.ditchoom.io.datagram.Ecn
import com.ditchoom.io.datagram.HopLimit
import com.ditchoom.io.datagram.LocalAddress
import com.ditchoom.io.datagram.ReceivedDatagram
import com.ditchoom.transport.ExperimentalDatagramApi
import com.ditchoom.transport.SocketAddressAllocationTest
import com.sun.management.ThreadMXBean
import java.lang.management.ManagementFactory
import kotlin.test.Test
import kotlin.test.assertTrue
import com.ditchoom.testshared.AllocationWindows

/**
 * The runtime witness for the receive path's allocation promise: lending one datagram to a block ([DatagramLender.lend]) and
 * reading its control-plane fields costs nothing per datagram, whether the control plane is known (a [HopLimit] and a
 * [LocalAddress] are `@JvmInline` value classes, bare `Int` / bare reference fields of [ReceivedDatagram]) or all
 * [Ecn.Unknown] / [HopLimit.Unknown] / [LocalAddress.Unknown]. If either value class boxed, or the lease or the view allocated,
 * the loops below would allocate per datagram and blow past the slack.
 *
 * Mirrors [SocketAddressAllocationTest]'s HotSpot `ThreadMXBean` methodology.
 */
class DatagramValueClassAllocationTest {
    private val bean = ManagementFactory.getThreadMXBean() as ThreadMXBean

    private inline fun allocatedBytes(block: () -> Unit): Long {
        val tid = Thread.currentThread().id
        val before = AllocationWindows.allocatedBytes(tid)
        block()
        val after = AllocationWindows.allocatedBytes(tid)
        return after - before
    }

    /** Take the minimum over several trials to squeeze out measurement/JIT noise. */
    private inline fun minAllocatedBytes(
        trials: Int,
        block: () -> Unit,
    ): Long {
        var min = Long.MAX_VALUE
        repeat(trials) {
            val b = allocatedBytes(block)
            if (b < min) min = b
        }
        return min
    }

    @OptIn(ExperimentalDatagramApi::class)
    @Test
    fun knownControlPlaneValuesAddNoAllocationOverTheDatagramItself() {
        if (!bean.isThreadAllocatedMemorySupported) return // HotSpot only; skip elsewhere.
        bean.isThreadAllocatedMemoryEnabled = true

        val n = 1000
        val sharedPayload: PlatformBuffer = BufferFactory.Default.allocate(1.bytes)
        val peer = SocketAddress(IpAddress("10.0.0.1"), Port(1111))
        val local = SocketAddress(IpAddress("10.0.0.2"), Port(2222))
        val knownLocal = LocalAddress.of(local)
        val lender = DatagramLender()

        var blackhole = 0L
        val handler =
            DatagramHandler { datagram ->
                blackhole +=
                    datagram.hopLimit.fold({ it.toLong() }, { 0L }) + datagram.localAddress.fold({ 1L }, { 0L })
            }

        // N datagrams with fully-known control plane: HopLimit.of + LocalAddress.of + Ecn.Ce. The hop limit varies per
        // iteration so nothing can be constant-folded away.
        val knownLoop: () -> Unit = {
            for (i in 0 until n) lender.lend(sharedPayload, peer, Ecn.Ce, knownLocal, HopLimit.of(i % 256), handler)
        }

        // N datagrams with the all-Unknown control plane: the baseline cost of lending one.
        val unknownLoop: () -> Unit = {
            for (i in 0 until n) lender.lend(sharedPayload, peer, Ecn.Unknown, LocalAddress.Unknown, HopLimit.Unknown, handler)
        }

        // Warm up both paths (JIT, class init, first ThreadMXBean call).
        repeat(20) {
            knownLoop()
            unknownLoop()
        }

        val knownBytes = minAllocatedBytes(10, knownLoop)
        val unknownBytes = minAllocatedBytes(10, unknownLoop)

        // Keep blackhole observable so the loops can't be optimized away.
        assertTrue(blackhole != Long.MIN_VALUE)

        // Lending allocates nothing per datagram, known control plane or not: both loops stay within measurement slack, nowhere
        // near the >= 16 bytes/datagram a boxed HopLimit or LocalAddress, or a per-datagram view or lease, would cost.
        assertTrue(knownBytes < 1024, "lending known-control-plane datagrams must not allocate (known=$knownBytes over $n datagrams)")
        assertTrue(unknownBytes < 1024, "lending all-Unknown datagrams must not allocate (unknown=$unknownBytes over $n datagrams)")
    }
}
