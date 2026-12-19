@file:OptIn(
    InternalIoApi::class,
    InternalSocketApi::class,
    InternalDatagramLoopApi::class,
    ExperimentalSansIoApi::class,
    ExperimentalForeignApi::class,
)

package com.ditchoom.udp

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.deterministic
import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.datagram.DatagramLink
import com.ditchoom.io.datagram.DatagramRefusal
import com.ditchoom.io.datagram.LinkWaits
import com.ditchoom.io.datagram.PeerFamily
import com.ditchoom.io.datagram.PeerKey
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
class DarwinDatagramEngine internal constructor(
    factory: BufferFactory,
    /** Takes a socket of no family's port from the IPv4 table: a seam so a test can ask that table for a port it knows is held. */
    private val probe: (requested: Int) -> Int,
) : DatagramEngine {
    constructor(factory: BufferFactory = BufferFactory.deterministic()) : this(factory, UdpSocket::wildcardPortOwnedForIpv4)

    private val posix = PosixDatagramEngine(factory)
    private val network = NwDatagramEngine()

    override fun open(spec: LinkSpec): Opened =
        when (spec.peering) {
            is Peering.Connected -> network.open(spec)
            is Peering.Unconnected -> if (spec.local.family == PeerFamily.Unknown) openDualStack(spec) else posix.open(oneAtATime(spec))
        }

    /**
     * A socket of no family: dual-stack where the host has IPv6. The kernel draws the port of a dual-stack bind from the IPv6 table, and
     * on Darwin that bind does not own the port's IPv4 half: an IPv4 wildcard holder of the same port keeps every IPv4 datagram, and the
     * socket is open, healthy and deaf over IPv4 for good. So the port is taken from the IPv4 table first and the dual-stack socket
     * binds that port, by the draw policy [UdpSocket.bind] runs too ([drawDualStackPort]).
     */
    private fun openDualStack(spec: LinkSpec): Opened =
        try {
            val drawn =
                drawDualStackPort(
                    0,
                    probe = probe,
                    bind = { port ->
                        val opened = posix.open(oneAtATime(withLocal(spec, PeerKey.v6(port, 0L, 0L))))
                        when ((opened as? Opened.Refused)?.refusal) {
                            DatagramRefusal.Address.InUse -> PortDraw.Taken
                            // No IPv6 on the host: the socket of the IPv4 wildcard, as before.
                            DatagramRefusal.Address.FamilyUnsupported -> PortDraw.Bound(posix.open(oneAtATime(spec)))
                            else -> PortDraw.Bound(opened)
                        }
                    },
                )
            (drawn as? PortDraw.Bound)?.value ?: Opened.Refused(DatagramRefusal.Address.InUse)
        } catch (e: UdpBindException) {
            // The IPv4 table could not say (or has no port to give): what the probe saw is the refusal, or the socket of no proof as before.
            if (e.error is UdpBindError.AddressInUse) Opened.Refused(DatagramRefusal.Address.InUse) else posix.open(oneAtATime(spec))
        }

    private fun withLocal(
        spec: LinkSpec,
        local: PeerKey,
    ): LinkSpec =
        LinkSpec(
            local,
            Peering.Unconnected,
            spec.binding,
            spec.share,
            spec.buffers,
            UdpBatching.OneDatagramPerCall,
            spec.fragmentation,
            spec.watch,
            spec.at,
        )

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
