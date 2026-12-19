@file:OptIn(InternalIoApi::class, InternalSocketApi::class, InternalDatagramLoopApi::class, ExperimentalSansIoApi::class)

package com.ditchoom.udp

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.deterministic
import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.datagram.DatagramLink
import com.ditchoom.io.datagram.LinkWaits
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.transport.InternalSocketApi
import platform.posix.F_GETFD
import platform.posix.fcntl

/**
 * The datagram engine of Apple's Kotlin/Native targets, which opens each socket the way the platform's own UDP code does:
 * - a socket of one peer ([Peering.Connected]) is a Network.framework connection ([NwDatagramEngine]), which follows the device's paths;
 * - a socket of any peer ([Peering.Unconnected]) is a POSIX datagram socket ([PosixDatagramEngine], over qnet), dual-stack where the
 *   host has IPv6, with the destination of each datagram and the source of each reply.
 *
 * Darwin's batched calls (`sendmsg_x`, `recvmsg_x`, which are outside the public SDK) stay off: every POSIX socket here is opened for
 * one datagram per call, whatever [LinkSpec.batching] asks. They plug in at [oneAtATime]: pass [LinkSpec.batching] through and
 * [PosixDatagramLink] chooses them from what the kernel offers, as it does on Linux.
 */
@InternalDatagramLoopApi
class DarwinDatagramEngine(
    factory: BufferFactory = BufferFactory.deterministic(),
) : DatagramEngine {
    private val posix = PosixDatagramEngine(factory)
    private val network = NwDatagramEngine()

    override fun open(spec: LinkSpec): Opened =
        when (spec.peering) {
            is Peering.Connected -> network.open(spec)
            is Peering.Unconnected -> posix.open(oneAtATime(spec))
        }

    /** Whether the socket under [link] is still open: a descriptor Darwin still knows, or a connection that neither failed nor was closed. */
    fun isOpen(link: DatagramLink): Boolean =
        if (link is NwDatagramLink) {
            link.isOpen()
        } else {
            when (val waits = link.waits) {
                is LinkWaits.Readiness -> fcntl(waits.fd, F_GETFD) >= 0
                is LinkWaits.Channel, is LinkWaits.Completions, is LinkWaits.Callbacks -> false
            }
        }

    private fun oneAtATime(spec: LinkSpec): LinkSpec =
        LinkSpec(
            spec.local,
            spec.peering,
            spec.binding,
            spec.share,
            spec.buffers,
            UdpBatching.OneDatagramPerCall,
            spec.fragmentation,
            spec.watch,
            spec.at,
        )
}
