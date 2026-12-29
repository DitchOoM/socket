@file:OptIn(ExperimentalForeignApi::class, InternalIoApi::class, InternalSocketApi::class, InternalDatagramLoopApi::class)

package com.ditchoom.udp

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.deterministic
import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.datagram.DatagramRefusal
import com.ditchoom.transport.InternalSocketApi
import com.ditchoom.transport.NetworkBinding
import com.ditchoom.transport.NetworkPin
import com.ditchoom.udp.qnet.qn_close
import com.ditchoom.udp.qnet.qn_interface_mtus
import com.ditchoom.udp.qnet.qn_spec_layout
import com.ditchoom.udp.qnet.qn_udp_capabilities
import com.ditchoom.udp.qnet.qn_udp_group
import com.ditchoom.udp.qnet.qn_udp_open_socket
import com.ditchoom.udp.qnet.qn_udp_recv
import com.ditchoom.udp.qnet.qn_udp_recv_coalesced
import com.ditchoom.udp.qnet.qn_udp_send
import com.ditchoom.udp.qnet.qn_udp_set_dont_fragment
import com.ditchoom.udp.qnet.qn_udp_set_gro
import com.ditchoom.udp.qnet.qn_udp_set_option
import kotlinx.cinterop.ExperimentalForeignApi

/**
 * The engine over POSIX datagram sockets: Kotlin/Native on Linux (watched by epoll, with no ring and no syscall the default container
 * profile blocks) and on Apple (watched by kqueue). It opens one socket per [open] with qnet (the C that native QUIC already runs on: socket set-up, `sendmmsg`,
 * `recvmmsg`, `UDP_SEGMENT`, `UDP_GRO`, packet info; on Darwin `sendmsg_x` and `recvmsg_x`), as a [QnetDatagramLink] whose [com.ditchoom.io.datagram.DatagramLink.waits]
 * is the descriptor for the loop's poller.
 *
 * A [NetworkPin.Interface] puts the socket on that interface before it binds. Any other [NetworkBinding] than that and the default route is
 * [DatagramRefusal.Pin.Unpinnable].
 * What batching a link has is what [UdpBatching] allows and
 * the kernel offers, and [com.ditchoom.io.datagram.DatagramLink.capability] says which.
 *
 * Memory comes from [factory], which must give native memory (as [BufferFactory.deterministic] does): the link's scratch is made
 * from it, and the blocks lent to a pass must be from a factory of the same kind. A factory that gives managed memory is refused at
 * [open] ([DatagramRefusal.LinkRefusal.Broken.Unsupported]).
 */
@InternalDatagramLoopApi
class PosixDatagramEngine(
    private val factory: BufferFactory = BufferFactory.deterministic(),
) : DatagramEngine {
    private val limits = InterfaceLimits { LinkedSocketCalls.readInterfaceMtus(factory) }

    override fun networkChanged() = limits.changed()

    override fun openWithoutWaiting(spec: LinkSpec): Opening = Opening.Settled(open(spec))

    override fun open(spec: LinkSpec): Opened =
        when (val binding = spec.binding) {
            NetworkBinding.DefaultRoute -> openQnetLink(LinkedSocketCalls, factory, spec, limits)
            is NetworkBinding.To ->
                when (binding.pin) {
                    is NetworkPin.Interface -> openQnetLink(LinkedSocketCalls, factory, spec, limits)
                    is NetworkPin.Handle, is NetworkPin.Kind -> Opened.Refused(DatagramRefusal.Pin.Unpinnable)
                }
        }.told(spec)
}

/** [QnetSocketCalls] over the C compiled into this binary. */
internal object LinkedSocketCalls : QnetSocketCalls {
    override fun layout(): Int = qn_spec_layout()

    override fun openSocket(spec: Long): Int = qn_udp_open_socket(spec)

    override fun capabilities(fd: Int): Int = qn_udp_capabilities(fd)

    override fun setGro(fd: Int): Int = qn_udp_set_gro(fd)

    override fun setDontFragment(
        fd: Int,
        family: Int,
    ): Int = qn_udp_set_dont_fragment(fd, family)

    override fun setOption(
        fd: Int,
        family: Int,
        option: Int,
        value: Int,
    ): Int = qn_udp_set_option(fd, family, option, value)

    override fun group(
        fd: Int,
        change: Int,
        group: Long,
        source: Long,
        via: Int,
    ): Int = qn_udp_group(fd, change, group, source, via)

    override fun interfaceMtus(
        out: Long,
        capacity: Int,
    ): Int = qn_interface_mtus(out, capacity)

    override fun send(
        fd: Int,
        family: Int,
        mode: Int,
        base: Long,
        stride: Int,
        records: Long,
        count: Int,
        segments: Int,
    ): Long = qn_udp_send(fd, family, mode, base, stride, records, count, segments)

    override fun receive(
        fd: Int,
        mode: Int,
        records: Long,
        count: Int,
        size: Int,
    ): Long = qn_udp_recv(fd, mode, records, count, size)

    override fun receiveCoalesced(
        fd: Int,
        records: Long,
        count: Int,
        size: Int,
    ): Long = qn_udp_recv_coalesced(fd, records, count, size)

    override fun close(fd: Int): Int = qn_close(fd)
}
