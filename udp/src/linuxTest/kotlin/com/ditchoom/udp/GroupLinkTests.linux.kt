@file:OptIn(
    ExperimentalForeignApi::class,
    InternalIoApi::class,
    InternalDatagramLoopApi::class,
    com.ditchoom.sansio.ExperimentalSansIoApi::class,
)

package com.ditchoom.udp

import com.ditchoom.address.InterfaceIndex
import com.ditchoom.buffer.BufferFactory
import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.datagram.Via
import com.ditchoom.transport.NetworkBinding
import com.ditchoom.transport.datagram.close
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.get
import kotlinx.cinterop.toKString
import platform.posix.if_freenameindex
import platform.posix.if_nameindex
import kotlin.test.Test
import kotlin.test.assertTrue

/** Every interface, the loopback first: one that has no address of [stack], or carries no group, refuses the join or gives nothing back. */
internal fun interfacesFor(stack: GroupStack): List<Via> {
    val all = if_nameindex() ?: return emptyList()
    val named =
        generateSequence(0) { it + 1 }
            .map { all[it] }
            .takeWhile { it.if_index != 0u }
            .map { (it.if_name?.toKString() ?: "") to it.if_index }
            .toList()
    if_freenameindex(all)
    return named.sortedByDescending { it.first == "lo" }.map { Via.of(InterfaceIndex(it.second.toLong())) }
}

/**
 * A link that shares its port and asks the system for one is handed a port no socket holds: with the sharing options set before the bind,
 * the system counts a port held by another sharing socket as free and hands it out again, and a datagram to this host then reaches one of
 * the two (a marker sent to a hearer's port went to another process's, and the hearer waited for it). Seven hundred open at once on a
 * range of about 28,000 ports make a repeat all but certain on the old order (more than 99.9 in 100), and the descriptor limit is 1,024.
 */
internal class PosixSharedPortTests {
    @Test
    fun aSharingLinkThatAsksForAnyPortIsNeverHandedAPortAnotherHolds() {
        val engine = PosixDatagramEngine(linkTestFactory)
        val bind = LinkBind.Group.of(GroupStack.V4).withSharing(GroupPort.Shared)
        val spec = LinkSpec.of(bind, NetworkBinding.DefaultRoute).withBatching(UdpBatching.OneDatagramPerCall)
        val rigs = ArrayList<LinkRig>()
        try {
            val seen = HashSet<Int>()
            repeat(700) {
                val rig = LinkRig(openOn(engine, spec), slots = 1)
                rigs += rig
                assertTrue(seen.add(rig.local.port), "port ${rig.local.port} was handed out to a second sharing link")
            }
        } finally {
            rigs.forEach { it.close() }
        }
    }
}

internal class PosixGroupLinkTests : GroupLinkContract() {
    override val engine = PosixDatagramEngine(linkTestFactory)

    override val loopbackOf = LoopbackDevice.LoopsByItself

    override fun groupInterfaces(stack: GroupStack) = interfacesFor(stack)
}

internal class PosixLinkFactsTests : LinkFactsContract() {
    override val engine = PosixDatagramEngine(linkTestFactory)
}

internal class PosixSharedLoopTests : SharedLoopContract() {
    override val engine = PosixDatagramEngine(linkTestFactory)
    override val clock =
        com.ditchoom.transport.TransportConfig.Default.clocks.monotonic

    override fun hearOnThisThread(
        mine: Throwable,
        heard: () -> Unit,
    ) = Reports.Printed
}

internal class PosixLoopPollerTests : LoopPollerContract() {
    override val engine = PosixDatagramEngine(linkTestFactory)
}

internal class PosixLoopsCloseTests : LoopsCloseContract() {
    override fun engineOver(factory: BufferFactory) = PosixDatagramEngine(factory)
}
