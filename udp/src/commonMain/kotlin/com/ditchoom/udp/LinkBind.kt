package com.ditchoom.udp

import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.datagram.OutOfRange
import com.ditchoom.io.datagram.PeerFamily
import com.ditchoom.io.datagram.PeerKey
import com.ditchoom.io.datagram.RangedValue
import com.ditchoom.outcome.Value
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.Watch
import com.ditchoom.sansio.Where
import com.ditchoom.transport.InternalSocketApi
import com.ditchoom.transport.NetworkBinding

/** The address stack a wildcard bind takes. Closed. */
@InternalDatagramLoopApi
enum class WildcardStack {
    /** One socket for IPv4 and IPv6 where the host has both (a dual-stack bind). Only with port 0: the engines draw the port. */
    Dual,
    V4,
    V6,
}

/** Where a link's socket binds: a wildcard on a stack, or one local address. There is no key that means "wildcard" by being empty. */
@InternalDatagramLoopApi
@OptIn(InternalIoApi::class)
sealed interface LinkBind {
    /** Every local address of [stack] on [port] (zero: the system draws). */
    @Value
    class Wildcard(
        val stack: WildcardStack,
        val port: Int = 0,
    ) : LinkBind {
        init {
            if (port !in 0..65535) throw OutOfRange(RangedValue.Port, port.toLong())
        }
    }

    /** The one local address [end] (its port zero: the system draws). */
    @Value
    class At(
        val end: PeerKey,
    ) : LinkBind

    /**
     * The key the engines bind: the end of [At], the wildcard of a single stack, or [PeerKey.Unknown] for the dual-stack wildcard (the
     * engines draw its port).
     */
    fun asKey(): PeerKey =
        when (this) {
            is At -> end
            is Wildcard ->
                when (stack) {
                    WildcardStack.Dual -> PeerKey.Unknown
                    WildcardStack.V4 -> PeerKey.v4(port, 0L)
                    WildcardStack.V6 -> PeerKey.v6(port, 0L, 0L)
                }
        }

    @InternalDatagramLoopApi
    companion object {
        /** The bind that names [key]: [PeerKey.Unknown] is the dual-stack wildcard, an all-zero address is that stack's wildcard, anything else is [At]. */
        fun of(key: PeerKey): LinkBind =
            when {
                key == PeerKey.Unknown -> Wildcard(WildcardStack.Dual)
                key.family == PeerFamily.V4 && key.ipv4 == 0u -> Wildcard(WildcardStack.V4, key.port)
                key.family == PeerFamily.V6 && key.hi == 0L && key.lo == 0L && key.scope == 0 -> Wildcard(WildcardStack.V6, key.port)
                else -> At(key)
            }
    }
}

/** Builds a [LinkSpec]: every choice has a default except where the socket binds. */
@InternalDatagramLoopApi
@OptIn(InternalIoApi::class, InternalSocketApi::class, ExperimentalSansIoApi::class)
class LinkSpecBuilder(
    private val bind: LinkBind,
) {
    private var peering: Peering = Peering.AnyPeer
    private var binding: NetworkBinding = NetworkBinding.DefaultRoute
    private var share: PortShare = PortShare.Alone
    private var buffers: SocketBufferSizes = SocketBufferSizes.PlatformDefault
    private var batching: UdpBatching = UdpBatching.Newest
    private var fragmentation: Fragmentation = Fragmentation.Allowed
    private var watch: Watch = Watch.Off
    private var at: Where.Link = Where.Link("udp")

    fun peering(value: Peering) = apply { peering = value }

    fun binding(value: NetworkBinding) = apply { binding = value }

    fun share(value: PortShare) = apply { share = value }

    fun buffers(value: SocketBufferSizes) = apply { buffers = value }

    fun batching(value: UdpBatching) = apply { batching = value }

    fun fragmentation(value: Fragmentation) = apply { fragmentation = value }

    fun watch(value: Watch) = apply { watch = value }

    fun at(value: Where.Link) = apply { at = value }

    fun build(): LinkSpec = LinkSpec(bind, peering, binding, share, buffers, batching, fragmentation, watch, at)
}
