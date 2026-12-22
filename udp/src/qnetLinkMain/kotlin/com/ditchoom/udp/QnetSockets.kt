@file:OptIn(InternalIoApi::class, InternalSocketApi::class, InternalDatagramLoopApi::class)

package com.ditchoom.udp

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.ByteCount
import com.ditchoom.buffer.bytes
import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.datagram.DatagramRefusal
import com.ditchoom.io.datagram.GrantedSocketBuffers
import com.ditchoom.io.datagram.LinkFamilies
import com.ditchoom.io.datagram.PeerFamily
import com.ditchoom.io.datagram.PeerKey
import com.ditchoom.transport.InternalSocketApi
import com.ditchoom.transport.NetworkBinding

/** The library this process loaded lays its blocks out otherwise than [Qn] says: an engine built from other sources than its library. */
internal class QnetLayoutMismatch(
    val expected: Int,
    val actual: Int,
) : IllegalStateException("qnet's record layout is $actual, this engine was written for $expected")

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
        val families: LinkFamilies,
        val granted: GrantedSocketBuffers.Granted,
        val caps: Int,
        val gro: GroState,
        /** The facts the kernel agreed to report with each datagram: `QN_TELL_*`. */
        val tells: Int,
        val source: SendSource,
        val fragmentation: FragmentationSaid,
    ) : MadeSocket {
        val hasMulti: Boolean get() = caps and Qn.CAP_MULTI != 0
        val usesPrivateCalls: Boolean get() = caps and Qn.CAP_PRIVATE != 0
        val isDarwin: Boolean get() = caps and Qn.CAP_DARWIN != 0
        val hasSegments: Boolean get() = caps and Qn.CAP_GSO != 0
        val segmentCeiling: Int get() = caps shr Qn.CAP_SEGMENTS_SHIFT
        val hasGro: Boolean get() = caps and Qn.CAP_GRO != 0
    }
}

/** Whether the kernel joins received datagrams (`UDP_GRO`). */
internal enum class GroState { Off, On }

/** Where a datagram's source comes from; [code] is qnet's word for it. */
internal enum class SendSource(
    val code: Int,
) {
    /** Each datagram names it: an unconnected socket on a wildcard has several. */
    Named(Qn.SOURCE_NAMED),

    /** The address the socket is bound to. */
    Bound(Qn.SOURCE_BOUND),

    /** The socket is connected: its target is known too. */
    Connected(Qn.SOURCE_CONNECTED),
}

/** Where it is said whether a datagram may be cut on its way. */
internal enum class FragmentationSaid {
    /** By each datagram: IPv6 alone, on a socket that forbids none itself. */
    PerDatagram,

    /** By the socket, for all of them. */
    PerSocket,
}

/** Whether a spec can be opened at all by an engine over qnet or the JDK. */
internal sealed interface SpecCheck {
    data object Fits : SpecCheck

    class Refused(
        val refusal: DatagramRefusal.OpenRefusal,
    ) : SpecCheck
}

/** What stops [spec] before any socket is made: what this engine has not, and a request that contradicts itself. */
internal fun checked(spec: LinkSpec): SpecCheck {
    if (spec.share != PortShare.Alone) return SpecCheck.Refused(DatagramRefusal.LinkRefusal.Broken.Unsupported)
    return when (val peering = spec.peering) {
        Peering.AnyPeer -> SpecCheck.Fits
        is Peering.OnePeer ->
            when {
                // A socket of one peer hears no group: what it would join could never arrive.
                spec.bind is LinkBind.Group -> SpecCheck.Refused(DatagramRefusal.LinkRefusal.Broken.Invalid)
                peering.peer.family == PeerFamily.Unknown -> SpecCheck.Refused(DatagramRefusal.Address.Unavailable)
                else -> SpecCheck.Fits
            }
    }
}

/** Opens [spec]'s socket and the link over it, with [open] choosing how the first socket is made. */
internal fun openQnetLink(
    calls: QnetSocketCalls,
    factory: BufferFactory,
    spec: LinkSpec,
    limits: InterfaceLimits,
    open: () -> MadeSocket = { makeSocket(calls, factory, spec, spec.bind) },
): Opened {
    val check = checked(spec)
    if (check is SpecCheck.Refused) return Opened.Refused(check.refusal)
    if (calls.layout() != Qn.LAYOUT) throw QnetLayoutMismatch(Qn.LAYOUT, calls.layout())
    val first =
        try {
            when (val made = open()) {
                is MadeSocket.Failed -> return Opened.Refused(made.refusal.forOpen())
                is MadeSocket.Ready -> made
            }
        } catch (unsupported: UnsupportedMemory) {
            return Opened.Refused(unsupported.refusal)
        }
    val link =
        try {
            QnetDatagramLink(calls, first, spec, factory, limits)
        } catch (unsupported: UnsupportedMemory) {
            calls.close(first.fd)
            return Opened.Refused(unsupported.refusal)
        } catch (failed: Throwable) {
            // Whatever else stopped the link being made, the socket opened for it is not left open.
            calls.close(first.fd)
            throw failed
        }
    return Opened.Link(link, QnetLinkPaths(link), link.groups, first.local, first.granted)
}

/** Opens and sets up one socket of [spec], bound as [bind] says: at the open, and again by a re-open. */
internal fun makeSocket(
    calls: QnetSocketCalls,
    factory: BufferFactory,
    spec: LinkSpec,
    bind: LinkBind,
): MadeSocket {
    val made = makeSocketOn(calls, factory, spec, bind)
    // A host without IPv6 has IPv4 for a link that asked for both.
    val alone = made is MadeSocket.Failed && made.refusal == DatagramRefusal.Address.FamilyUnsupported && bind.isDualStack()
    return if (alone) makeSocketOn(calls, factory, spec, LinkBind.Wildcard(WildcardStack.V4, bind.address().port)) else made
}

private fun makeSocketOn(
    calls: QnetSocketCalls,
    factory: BufferFactory,
    spec: LinkSpec,
    bind: LinkBind,
): MadeSocket {
    val block = Scratch.of(factory, Qn.SPEC_BYTES)
    try {
        block.clear()
        val address = bind.address()
        block.putKey(Qn.SPEC_BIND, address)
        block.putInt(Qn.SPEC_SHARE, shareOf(bind))
        block.putInt(Qn.SPEC_STACK, stackOf(bind))
        block.putInt(Qn.SPEC_TELL, tellsOf(bind))
        block.putLong(Qn.SPEC_NET, networkHandleOf(spec.binding))
        val peering = spec.peering
        if (peering is Peering.OnePeer) block.putKey(Qn.SPEC_PEER, peering.peer)
        val sizes = spec.buffers
        if (sizes is SocketBufferSizes.Sized) {
            block.putInt(Qn.SPEC_RCVBUF, sizes.receive.capped())
            block.putInt(Qn.SPEC_SNDBUF, sizes.send.capped())
        }
        val fd = calls.openSocket(block.address)
        if (fd < 0) return MadeSocket.Failed(refusalOfOpen(fd))
        val family = if (address.family == PeerFamily.V6) 6 else 4
        val refused = setUp(calls, fd, family, spec, bind)
        if (refused < 0) {
            calls.close(fd)
            return MadeSocket.Failed(refusalOfQnet(-refused, 0))
        }
        val caps = calls.capabilities(fd)
        val groAllowed = spec.batching == UdpBatching.Newest || spec.batching == UdpBatching.PublicCallsOnly
        val local = keyAt(block.address + Qn.SPEC_LOCAL)
        val families = familiesOf(bind)
        return MadeSocket.Ready(
            fd = fd,
            family = family,
            local = local,
            families = families,
            granted =
                GrantedSocketBuffers.Granted(
                    send = block.getInt(Qn.SPEC_GRANTED_SND).bytes,
                    receive = block.getInt(Qn.SPEC_GRANTED_RCV).bytes,
                ),
            caps = caps,
            gro = if (groAllowed && caps and Qn.CAP_GRO != 0 && calls.setGro(fd) == 1) GroState.On else GroState.Off,
            tells = block.getInt(Qn.SPEC_TELL),
            source =
                when {
                    peering != Peering.AnyPeer -> SendSource.Connected
                    local.hi == 0L && local.lo == 0L -> SendSource.Named
                    else -> SendSource.Bound
                },
            fragmentation =
                if (families == LinkFamilies.V6 && spec.fragmentation == Fragmentation.Allowed) {
                    FragmentationSaid.PerDatagram
                } else {
                    FragmentationSaid.PerSocket
                },
        )
    } finally {
        block.free()
    }
}

/** The options an open socket is given, in order: 0, or the first refusal. */
private fun setUp(
    calls: QnetSocketCalls,
    fd: Int,
    family: Int,
    spec: LinkSpec,
    bind: LinkBind,
): Int {
    if (spec.fragmentation == Fragmentation.DontFragment) {
        val refused = calls.setDontFragment(fd, family)
        if (refused < 0) return refused
    }
    val hops = spec.hopLimit.fold(known = { calls.setOption(fd, family, Qn.OPTION_HOPS, it) }, unknown = { 0 })
    if (hops < 0) return hops
    if (bind !is LinkBind.Group) return 0
    return calls.setOption(fd, family, Qn.OPTION_GROUP_LOOP, if (bind.loop == GroupLoop.HearOwn) 1 else 0)
}

private fun shareOf(bind: LinkBind): Int =
    when (bind) {
        is LinkBind.At, is LinkBind.Wildcard -> Qn.SHARE_NONE
        is LinkBind.Group -> if (bind.sharing == GroupPort.Shared) Qn.SHARE_GROUP_PORT else Qn.SHARE_GROUP
    }

private fun stackOf(bind: LinkBind): Int =
    when (bind) {
        is LinkBind.At -> Qn.STACK_DUAL
        is LinkBind.Wildcard -> if (bind.stack == WildcardStack.V6) Qn.STACK_ONLY else Qn.STACK_DUAL
        is LinkBind.Group -> if (bind.stack == GroupStack.V6) Qn.STACK_ONLY else Qn.STACK_DUAL
    }

/** The ECN mark is every link's; the hop limit is asked for where a protocol checks it (mDNS wants 255), as each fact is work per datagram. */
private fun tellsOf(bind: LinkBind): Int = if (bind is LinkBind.Group) Qn.TELL_MARK or Qn.TELL_HOPS else Qn.TELL_MARK

private fun familiesOf(bind: LinkBind): LinkFamilies =
    when {
        bind.isDualStack() -> LinkFamilies.Both
        bind.address().family == PeerFamily.V6 -> LinkFamilies.V6
        else -> LinkFamilies.V4
    }

private fun ByteCount.capped(): Int = inWholeBytes.coerceAtMost(Int.MAX_VALUE.toLong()).toInt()

/** The network handle qnet pins a socket to for [binding]: the Android handle, or 0 for the default route (and for a binding qnet cannot pin). */
internal fun networkHandleOf(binding: NetworkBinding): Long = if (binding is NetworkBinding.Handle) binding.value else 0L

/**
 * This engine's one socket and no second beside it, except a re-open of the first on the same address. [reopen] is the loop's:
 * with the descriptor out of its poller, because the new socket binds the same port.
 */
internal class QnetLinkPaths(
    private val link: QnetDatagramLink,
) : LinkPaths {
    override fun openBeside(
        local: PeerKey,
        binding: NetworkBinding,
    ): Beside = Beside.Unsupported

    override fun settleBeside(): Beside = Beside.Unsupported

    override fun promote() = Unit

    override fun reopen(): Reopened = link.reopen()

    override fun closeSecond() = Unit
}
