@file:OptIn(ExperimentalForeignApi::class, InternalIoApi::class, InternalSocketApi::class, InternalDatagramLoopApi::class)

package com.ditchoom.udp

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.deterministic
import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.datagram.DatagramRefusal
import com.ditchoom.io.datagram.GrantedSocketBuffers
import com.ditchoom.io.datagram.PeerFamily
import com.ditchoom.io.datagram.PeerKey
import com.ditchoom.transport.InternalSocketApi
import com.ditchoom.transport.NetworkBinding
import com.ditchoom.udp.qnet.QN_CAP_GRO
import com.ditchoom.udp.qnet.QN_CAP_GSO
import com.ditchoom.udp.qnet.QN_CAP_MULTI
import com.ditchoom.udp.qnet.QN_CAP_SEGMENTS_SHIFT
import com.ditchoom.udp.qnet.QN_SPEC_BIND
import com.ditchoom.udp.qnet.QN_SPEC_BYTES
import com.ditchoom.udp.qnet.QN_SPEC_GRANTED_RCV
import com.ditchoom.udp.qnet.QN_SPEC_GRANTED_SND
import com.ditchoom.udp.qnet.QN_SPEC_LOCAL
import com.ditchoom.udp.qnet.QN_SPEC_PEER
import com.ditchoom.udp.qnet.QN_SPEC_RCVBUF
import com.ditchoom.udp.qnet.QN_SPEC_SNDBUF
import com.ditchoom.udp.qnet.qn_close
import com.ditchoom.udp.qnet.qn_udp_capabilities
import com.ditchoom.udp.qnet.qn_udp_open_socket
import com.ditchoom.udp.qnet.qn_udp_set_dont_fragment
import com.ditchoom.udp.qnet.qn_udp_set_gro
import kotlinx.cinterop.ByteVar
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.IntVar
import kotlinx.cinterop.alloc
import kotlinx.cinterop.allocArray
import kotlinx.cinterop.convert
import kotlinx.cinterop.get
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.ptr
import kotlinx.cinterop.set
import kotlinx.cinterop.toLong
import kotlinx.cinterop.value
import platform.posix.IPPROTO_IP
import platform.posix.IPPROTO_IPV6
import platform.posix.setsockopt

/**
 * The engine over Linux sockets and epoll: Kotlin/Native on Linux, with no ring and no syscall the default container
 * profile blocks. It opens one socket per [open] with qnet (the C that native QUIC already runs on: socket set-up, `sendmmsg`,
 * `recvmmsg`, `UDP_SEGMENT`, `UDP_GRO`, packet info), as an [EpollDatagramLink] whose [com.ditchoom.io.datagram.DatagramLink.waits]
 * is the descriptor for the loop's poller.
 *
 * What it does not do, and says so when asked: [NetworkBinding] other than the default route ([DatagramRefusal.Pin.Unpinnable]),
 * [PortShare.BesideWildcard] ([DatagramRefusal.Unsupported]: Linux asks `SO_REUSEADDR` of the wildcard socket too, which this does
 * not set), and a second socket beside the first ([Beside.Unsupported]). What batching a link has is what [UdpBatching] allows and
 * the kernel offers, and [com.ditchoom.io.datagram.DatagramLink.capability] says which.
 *
 * Memory comes from [factory], which must give native memory (as [BufferFactory.deterministic] does): the link's scratch is made
 * from it, and the blocks lent to a pass must be from a factory of the same kind. A factory that gives managed memory is refused at
 * [open] ([DatagramRefusal.Unsupported]).
 */
@InternalDatagramLoopApi
class EpollDatagramEngine(
    private val factory: BufferFactory = BufferFactory.deterministic(),
    /** How many peers' keys each link keeps, before it starts over. */
    private val maxCachedPeers: Int = 256,
) : DatagramEngine {
    override fun open(spec: LinkSpec): Opened = openSocket(spec).told(spec)

    private fun openSocket(spec: LinkSpec): Opened {
        if (spec.binding != NetworkBinding.DefaultRoute) return Opened.Refused(DatagramRefusal.Pin.Unpinnable)
        if (spec.share != PortShare.Alone) return Opened.Refused(DatagramRefusal.Unsupported)
        val peering = spec.peering
        if (peering is Peering.Connected && peering.peer.family == PeerFamily.Unknown) {
            return Opened.Refused(DatagramRefusal.Address.Unavailable)
        }
        val first =
            when (val made = makeSocket(spec, spec.local)) {
                is MadeSocket.Failed -> return Opened.Refused(made.refusal)
                is MadeSocket.Ready -> made
            }
        val link =
            try {
                EpollDatagramLink(first, spec, factory, maxCachedPeers)
            } catch (unsupported: UnsupportedMemory) {
                qn_close(first.fd)
                return Opened.Refused(DatagramRefusal.Unsupported)
            } catch (failed: Throwable) {
                // Whatever else stopped the link being made, the socket opened for it is not left open.
                qn_close(first.fd)
                throw failed
            }
        val granted = GrantedSocketBuffers.Granted(send = first.grantedSend.bytes, receive = first.grantedReceive.bytes)
        return Opened.Link(link, EpollLinkPaths(link), first.local, granted)
    }
}

/** The factory the engine was given makes memory C cannot address. */
internal class UnsupportedMemory : RuntimeException()

/** What opening one socket came to. */
internal sealed interface MadeSocket {
    class Failed(
        val refusal: DatagramRefusal,
    ) : MadeSocket

    /** A socket set up as the spec asks: [family] is 4 or 6 as qnet names the kernel's family, [caps] what the kernel offers. */
    class Ready(
        val fd: Int,
        val family: Int,
        val local: PeerKey,
        val grantedSend: Long,
        val grantedReceive: Long,
        val caps: Int,
        val groOn: Boolean,
        val ecnReported: Boolean,
    ) : MadeSocket {
        val hasMulti: Boolean get() = caps and QN_CAP_MULTI != 0
        val hasSegments: Boolean get() = caps and QN_CAP_GSO != 0
        val segmentCeiling: Int get() = caps shr QN_CAP_SEGMENTS_SHIFT
        val hasGro: Boolean get() = caps and QN_CAP_GRO != 0
    }
}

/** Opens and sets up one socket of [spec], bound to [bind]: used by [EpollDatagramEngine.open] and again by a re-open. */
internal fun makeSocket(
    spec: LinkSpec,
    bind: PeerKey,
): MadeSocket {
    // A bind of no family is the dual-stack wildcard where the host has IPv6, else the IPv4 one.
    val wildcard = bind.family == PeerFamily.Unknown
    var made = makeSocketOn(spec, if (wildcard) PeerKey.v6(0, 0L, 0L) else bind)
    if (wildcard && made is MadeSocket.Failed && made.refusal == DatagramRefusal.Address.FamilyUnsupported) {
        made = makeSocketOn(spec, PeerKey.v4(0, 0L))
    }
    return made
}

private fun makeSocketOn(
    spec: LinkSpec,
    bind: PeerKey,
): MadeSocket =
    memScoped {
        val block = allocArray<ByteVar>(QN_SPEC_BYTES)
        for (i in 0 until QN_SPEC_BYTES) block[i] = 0
        val at = block.toLong()
        putKey(at + QN_SPEC_BIND, bind)
        when (val peering = spec.peering) {
            Peering.Unconnected -> Unit
            is Peering.Connected -> putKey(at + QN_SPEC_PEER, peering.peer)
        }
        val sizes = spec.buffers
        if (sizes is SocketBufferSizes.Sized) {
            putInt(
                at + QN_SPEC_RCVBUF,
                sizes.receive.inWholeBytes
                    .coerceAtMost(Int.MAX_VALUE.toLong())
                    .toInt(),
            )
            putInt(
                at + QN_SPEC_SNDBUF,
                sizes.send.inWholeBytes
                    .coerceAtMost(Int.MAX_VALUE.toLong())
                    .toInt(),
            )
        }
        val fd = qn_udp_open_socket(at)
        if (fd < 0) return@memScoped MadeSocket.Failed(refusalOfOpen(fd))
        val family = if (bind.family == PeerFamily.V6) 6 else 4
        if (spec.fragmentation == Fragmentation.Never) {
            val refused = qn_udp_set_dont_fragment(fd, family)
            if (refused < 0) {
                qn_close(fd)
                return@memScoped MadeSocket.Failed(refusalOfQnet(-refused, 0))
            }
        }
        val ecn = askForEcn(fd, family)
        val caps = qn_udp_capabilities(fd)
        val groAllowed = (spec.batching == UdpBatching.Newest || spec.batching == UdpBatching.PublicCallsOnly)
        val groOn = groAllowed && caps and QN_CAP_GRO != 0 && qn_udp_set_gro(fd) == 1
        val localAt = at + QN_SPEC_LOCAL
        val local = keyAt(localAt)
        MadeSocket.Ready(
            fd = fd,
            family = family,
            local = local,
            grantedSend = getInt(at + QN_SPEC_GRANTED_SND).toLong(),
            grantedReceive = getInt(at + QN_SPEC_GRANTED_RCV).toLong(),
            caps = caps,
            groOn = groOn,
            ecnReported = ecn,
        )
    }

/** Asks the kernel to report each datagram's TOS or traffic class, which carries the ECN bits; false when it will not. */
private fun askForEcn(
    fd: Int,
    family: Int,
): Boolean =
    memScoped {
        val on = alloc<IntVar>()
        on.value = 1
        val v4 = setsockopt(fd, IPPROTO_IP, IP_RECVTOS, on.ptr, 4.convert()) == 0
        if (family == 6) {
            val v6 = setsockopt(fd, IPPROTO_IPV6, IPV6_RECVTCLASS, on.ptr, 4.convert()) == 0
            v4 && v6
        } else {
            v4
        }
    }

/** `IP_RECVTOS` and `IPV6_RECVTCLASS`: the Linux numbers, which the platform bindings do not name. */
private const val IP_RECVTOS = 13
private const val IPV6_RECVTCLASS = 66

/**
 * This engine's one socket and no second beside it, except a re-open of the first on the same address. [reopen] is the loop's:
 * with the descriptor out of its poller, because the new socket binds the same port.
 */
@InternalDatagramLoopApi
internal class EpollLinkPaths(
    private val link: EpollDatagramLink,
) : LinkPaths {
    override fun openBeside(
        local: PeerKey,
        binding: NetworkBinding,
    ): Beside = Beside.Unsupported

    override fun settleBeside(): Beside = Beside.Unsupported

    override fun promote() = Unit

    override fun reopen(): Reopened =
        when (val refusal = link.reopen()) {
            null -> Reopened.SameEndpoint
            else -> Reopened.Refused(refusal)
        }

    override fun closeSecond() = Unit
}
