@file:OptIn(ExperimentalForeignApi::class, InternalIoApi::class, InternalDatagramLoopApi::class)

package com.ditchoom.udp

import com.ditchoom.address.InterfaceIndex
import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.datagram.Via
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.get
import kotlinx.cinterop.toKString
import platform.posix.if_freenameindex
import platform.posix.if_nameindex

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

internal class PosixGroupLinkTests : GroupLinkContract() {
    override val engine = PosixDatagramEngine(linkTestFactory)

    override fun groupInterfaces(stack: GroupStack) = interfacesFor(stack)
}

internal class PosixLinkFactsTests : LinkFactsContract() {
    override val engine = PosixDatagramEngine(linkTestFactory)
}
