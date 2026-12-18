package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.quic.quiche.core.udp.KernelSiblings
import com.ditchoom.quic.quiche.core.udp.ListenerPlan
import com.ditchoom.quic.quiche.core.udp.NativeHostAddresses
import com.ditchoom.quic.quiche.core.udp.Siblings
import com.ditchoom.quic.quiche.core.udp.SocketBounds
import com.ditchoom.quic.quiche.core.udp.SocketChoice
import com.ditchoom.quic.quiche.core.udp.SocketScope
import com.ditchoom.quic.quiche.core.udp.UnknownHostAddresses
import com.ditchoom.quic.quiche.core.udp.listenerScope
import com.ditchoom.quic.quiche.core.udp.plannerFor

/**
 * The plan for the sockets this listening socket holds beside itself, made before its table: [bounds] within the
 * descriptors left now, [choice]'s planner, and the host's addresses asked through one record of [memory].
 */
internal fun StackSocket.listenerPlan(
    bounds: SocketBounds,
    choice: SocketChoice,
    memory: EdgeMemory,
): ListenerPlan {
    val siblings = siblings()
    val within = bounds.within(siblings)
    val host =
        when (this) {
            is StackSocket.Native -> NativeHostAddresses(loop.shim, memory.native(ADDRESS_RECORD))
            is StackSocket.Jdk, is StackSocket.Linked, is StackSocket.Network, is StackSocket.Lent -> UnknownHostAddresses
        }
    return ListenerPlan(within, plannerFor(siblings, local(), choice, within, host), listenerScope())
}

/** What this listening socket's stack offers beside it: a native kernel's siblings, within the descriptors left now. */
private fun StackSocket.siblings(): Siblings =
    when (this) {
        is StackSocket.Native ->
            when (val kernel = socket.siblings) {
                is KernelSiblings.None -> Siblings.None
                is KernelSiblings.ByAddress -> Siblings.BySpecificity(kernel.kernel, loop.shim.fdBudget().coerceAtLeast(0))
            }
        is StackSocket.Jdk, is StackSocket.Linked, is StackSocket.Network, is StackSocket.Lent -> Siblings.None
    }

/** Which datagrams this listening socket takes. */
private fun StackSocket.listenerScope(): SocketScope =
    when (this) {
        is StackSocket.Native -> socket.listenerScope()
        is StackSocket.Jdk, is StackSocket.Linked, is StackSocket.Network, is StackSocket.Lent -> SocketScope.Wildcard
    }

/** One `qnet` address record. */
private const val ADDRESS_RECORD = 24
