@file:OptIn(InternalIoApi::class, InternalSocketApi::class, InternalDatagramLoopApi::class, InternalQnetApi::class)

package com.ditchoom.udp

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.deterministic
import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.datagram.DatagramLink
import com.ditchoom.io.datagram.DatagramRefusal
import com.ditchoom.io.datagram.GrantedSocketBuffers
import com.ditchoom.io.datagram.LinkWaits
import com.ditchoom.io.datagram.PeerFamily
import com.ditchoom.io.datagram.PeerKey
import com.ditchoom.outcome.Value
import com.ditchoom.transport.InternalSocketApi
import com.ditchoom.transport.NetworkBinding
import com.ditchoom.udp.natives.InternalQnetApi
import com.ditchoom.udp.natives.QnetBinding
import com.ditchoom.udp.natives.QnetCalls
import com.ditchoom.udp.natives.QnetCodes.QN_CAP_DARWIN
import com.ditchoom.udp.natives.QnetCodes.QN_CAP_GRO
import com.ditchoom.udp.natives.QnetCodes.QN_CAP_GSO
import com.ditchoom.udp.natives.QnetCodes.QN_CAP_MULTI
import com.ditchoom.udp.natives.QnetCodes.QN_CAP_PRIVATE
import com.ditchoom.udp.natives.QnetCodes.QN_CAP_SEGMENTS_SHIFT
import com.ditchoom.udp.natives.QnetCodes.QN_SPEC_BIND
import com.ditchoom.udp.natives.QnetCodes.QN_SPEC_BYTES
import com.ditchoom.udp.natives.QnetCodes.QN_SPEC_GRANTED_RCV
import com.ditchoom.udp.natives.QnetCodes.QN_SPEC_GRANTED_SND
import com.ditchoom.udp.natives.QnetCodes.QN_SPEC_LOCAL
import com.ditchoom.udp.natives.QnetCodes.QN_SPEC_NET
import com.ditchoom.udp.natives.QnetCodes.QN_SPEC_PEER
import com.ditchoom.udp.natives.QnetCodes.QN_SPEC_RCVBUF
import com.ditchoom.udp.natives.QnetCodes.QN_SPEC_SNDBUF
import com.ditchoom.udp.natives.QnetLoadRefusal
import com.ditchoom.udp.natives.qnetCallsOfThisRuntime

/**
 * The engine over qnet, the native library the QUIC stack already runs on: JVM (JDK 17 and newer, over JNI or FFM) and Android
 * (over JNI), on macOS, Linux and Android. It opens one socket per [open], as a [QnetDatagramLink] whose
 * [com.ditchoom.io.datagram.DatagramLink.waits] is the descriptor ([com.ditchoom.io.datagram.LinkWaits.Readiness]) for the
 * loop's own poller (qnet's kqueue or epoll), never the JDK's selector: the JDK's selector boxes a descriptor above 127 on
 * every wait.
 *
 * What batching a link has is what [UdpBatching] allows and the kernel offers, and
 * [com.ditchoom.io.datagram.DatagramLink.capability] says which: `sendmmsg`, `UDP_SEGMENT` and `UDP_GRO` on Linux and Android;
 * `sendmsg_x` and `recvmsg_x` on macOS (not for a connected socket's sends, which the library sends one `sendmsg` at a time:
 * the kernel's `sendmsg_x` sleeps for network memory on a connected socket).
 *
 * [NetworkBinding.Handle] pins the socket to that Android network before it binds (a pin the platform refuses is
 * [DatagramRefusal.Pin.Refused]).
 *
 * What it does not do, and says so when asked: any other [NetworkBinding] than the default route and a handle ([DatagramRefusal.Pin.Unpinnable]),
 * [PortShare.BesideWildcard] ([DatagramRefusal.Unsupported]: a wildcard listener's siblings are a server's, a later step), and a second socket beside the first ([Beside.Unsupported]: a user of the link opens its second as
 * a link of its own). Receive reports no ECN mark ([com.ditchoom.io.datagram.Ecn.Unknown]): qnet reads the mark when the
 * socket asks the kernel for it, and no call of the bindings sets that option.
 *
 * Memory comes from [factory], which must give native memory (as [BufferFactory.deterministic] does): the link's scratch is made
 * from it, and the blocks lent to a pass must be from a factory of the same kind. A factory that gives managed memory is refused at
 * [open] ([DatagramRefusal.Unsupported]).
 */
@InternalDatagramLoopApi
class QnetDatagramEngine(
    private val calls: QnetCalls,
    private val factory: BufferFactory = BufferFactory.deterministic(),
    /** How many peers' keys each link keeps, before it starts over. */
    private val maxCachedPeers: Int = 256,
) : DatagramEngine {
    /** Which binding carries this engine's calls. */
    val binding: QnetBinding get() = calls.binding

    override fun open(spec: LinkSpec): Opened = openSocket(spec).told(spec)

    /**
     * Whether the socket under [link] is still open: a link of this engine that was not closed, whose descriptor the kernel still
     * reports on. A closed link's descriptor number may be another socket's by now, so it is never asked.
     */
    fun isOpen(link: DatagramLink): Boolean =
        link is QnetDatagramLink &&
            !link.isClosed &&
            when (val waits = link.waits) {
                is LinkWaits.Readiness -> calls.udpError(waits.fd) >= 0
                is LinkWaits.Channel, is LinkWaits.Completions, is LinkWaits.Callbacks -> false
            }

    private fun openSocket(spec: LinkSpec): Opened {
        if (!pinnableByQnet(spec.binding)) return Opened.Refused(DatagramRefusal.Pin.Unpinnable)
        if (spec.share != PortShare.Alone) return Opened.Refused(DatagramRefusal.Unsupported)
        val peering = spec.peering
        if (peering is Peering.OnePeer && peering.peer.family == PeerFamily.Unknown) {
            return Opened.Refused(DatagramRefusal.Address.Unavailable)
        }
        val first =
            try {
                when (val made = makeSocket(calls, factory, spec, spec.local)) {
                    is MadeSocket.Failed -> return Opened.Refused(made.refusal)
                    is MadeSocket.Ready -> made
                }
            } catch (unsupported: UnsupportedMemory) {
                return Opened.Refused(DatagramRefusal.Unsupported)
            } catch (closed: NativeAccessClosedException) {
                return Opened.Refused(DatagramRefusal.NativeAccessClosed(closed.flag))
            }
        val link =
            try {
                QnetDatagramLink(calls, first, spec, factory, maxCachedPeers)
            } catch (unsupported: UnsupportedMemory) {
                calls.close(first.fd)
                return Opened.Refused(DatagramRefusal.Unsupported)
            } catch (closed: NativeAccessClosedException) {
                calls.close(first.fd)
                return Opened.Refused(DatagramRefusal.NativeAccessClosed(closed.flag))
            } catch (failed: Throwable) {
                // Whatever else stopped the link being made, the socket opened for it is not left open.
                calls.close(first.fd)
                throw failed
            }
        val granted = GrantedSocketBuffers.Granted(send = first.grantedSend.bytes, receive = first.grantedReceive.bytes)
        return Opened.Link(link, QnetLinkPaths(link), first.local, granted)
    }

    companion object {
        /**
         * The engine over the library of this host, or the refusal that says why there is none: [QnetLoadRefusal.LibraryAbsent] names the
         * `udp-natives-<host>` artifact to add, [QnetLoadRefusal.NoQnetForHost] a platform (Windows) the library is not built for.
         */
        fun ofThisHost(
            factory: BufferFactory = BufferFactory.deterministic(),
            maxCachedPeers: Int = 256,
        ): QnetEngineLoad =
            try {
                QnetEngineLoad.Ready(QnetDatagramEngine(qnetCallsOfThisRuntime(), factory, maxCachedPeers))
            } catch (refusal: QnetLoadRefusal) {
                QnetEngineLoad.Absent(refusal)
            }
    }
}

/** Whether this host has the native engine. */
@InternalDatagramLoopApi
sealed interface QnetEngineLoad {
    @Value
    class Ready(
        val engine: QnetDatagramEngine,
    ) : QnetEngineLoad

    /** [why] names what is missing; the artifact to add is in its message. */
    @Value
    class Absent(
        val why: QnetLoadRefusal,
    ) : QnetEngineLoad
}

/** Whether qnet can open a socket on [binding]: on the default route, or pinned to an Android network handle. */
internal fun pinnableByQnet(binding: NetworkBinding): Boolean =
    when (binding) {
        is NetworkBinding.DefaultRoute, is NetworkBinding.Handle -> true
        is NetworkBinding.Interface, is NetworkBinding.Kind -> false
    }

/** The network handle qnet pins a socket to for [binding]: the Android handle, or 0 for the default route (and for a binding qnet cannot pin). */
internal fun networkHandleOf(binding: NetworkBinding): Long = if (binding is NetworkBinding.Handle) binding.value else 0L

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
    ) : MadeSocket {
        val hasMulti: Boolean get() = caps and QN_CAP_MULTI != 0
        val usesPrivateCalls: Boolean get() = caps and QN_CAP_PRIVATE != 0
        val isDarwin: Boolean get() = caps and QN_CAP_DARWIN != 0
        val hasSegments: Boolean get() = caps and QN_CAP_GSO != 0
        val segmentCeiling: Int get() = caps shr QN_CAP_SEGMENTS_SHIFT
        val hasGro: Boolean get() = caps and QN_CAP_GRO != 0
    }
}

/** Opens and sets up one socket of [spec], bound to [bind]: used by [QnetDatagramEngine.open] and again by a re-open. */
internal fun makeSocket(
    calls: QnetCalls,
    factory: BufferFactory,
    spec: LinkSpec,
    bind: PeerKey,
): MadeSocket {
    // A bind of no family is the dual-stack wildcard where the host has IPv6, else the IPv4 one.
    val wildcard = bind.family == PeerFamily.Unknown
    val wanted = if (wildcard) PeerKey.v6(0, 0L, 0L) else bind
    var made = makeSocketOn(calls, factory, spec, if (wildcard) dualStackPortOnDarwin(calls, factory, spec, wanted) else bind)
    if (wildcard && made is MadeSocket.Failed && made.refusal == DatagramRefusal.Address.FamilyUnsupported) {
        made = makeSocketOn(calls, factory, spec, PeerKey.v4(0, 0L))
    }
    return made
}

/**
 * On Darwin a dual-stack wildcard bind does not own the IPv4 half of its port: the port is drawn from the IPv6 table, so an
 * unrelated IPv4 wildcard socket may hold the same one and take the IPv4 datagrams the dual-stack socket was named for. A
 * wildcard asked for port 0 therefore takes its port from the IPv4 table first (a probe socket, closed before the real bind), as the
 * JDK-channel UDP socket does. Linux binds the IPv4 wildcard too, and is not exposed. Any other bind is left as it was.
 */
private fun dualStackPortOnDarwin(
    calls: QnetCalls,
    factory: BufferFactory,
    spec: LinkSpec,
    wanted: PeerKey,
): PeerKey {
    if (!isDarwinHost || wanted.port != 0 || spec.peering != Peering.AnyPeer) return wanted
    val probe = makeSocketOn(calls, factory, spec, PeerKey.v4(0, 0L), probing = true)
    if (probe !is MadeSocket.Ready) return wanted
    calls.close(probe.fd)
    return PeerKey.v6(probe.local.port, 0L, 0L)
}

private val isDarwinHost: Boolean = System.getProperty("os.name").lowercase().let { "mac" in it || "darwin" in it }

private fun makeSocketOn(
    calls: QnetCalls,
    factory: BufferFactory,
    spec: LinkSpec,
    bind: PeerKey,
    probing: Boolean = false,
): MadeSocket {
    val block = Scratch.of(factory, QN_SPEC_BYTES)
    try {
        block.clear()
        block.putKey(QN_SPEC_BIND, bind)
        block.putLong(QN_SPEC_NET, networkHandleOf(spec.binding))
        when (val peering = spec.peering) {
            Peering.AnyPeer -> Unit
            is Peering.OnePeer -> block.putKey(QN_SPEC_PEER, peering.peer)
        }
        val sizes = spec.buffers
        if (sizes is SocketBufferSizes.Sized) {
            block.putInt(
                QN_SPEC_RCVBUF,
                sizes.receive.inWholeBytes
                    .coerceAtMost(Int.MAX_VALUE.toLong())
                    .toInt(),
            )
            block.putInt(
                QN_SPEC_SNDBUF,
                sizes.send.inWholeBytes
                    .coerceAtMost(Int.MAX_VALUE.toLong())
                    .toInt(),
            )
        }
        val fd = calls.udpOpenSocket(block.address)
        if (fd < 0) return MadeSocket.Failed(refusalOfOpen(fd))
        if (probing) return MadeSocket.Ready(fd, 4, keyAt(block.address + QN_SPEC_LOCAL), 0L, 0L, 0, false)
        val family = if (bind.family == PeerFamily.V6) 6 else 4
        if (spec.fragmentation == Fragmentation.DontFragment) {
            val refused = calls.udpSetDontFragment(fd, family)
            if (refused < 0) {
                calls.close(fd)
                return MadeSocket.Failed(refusalOfQnet(-refused, 0))
            }
        }
        val caps = calls.udpCapabilities(fd)
        val groAllowed = (spec.batching == UdpBatching.Newest || spec.batching == UdpBatching.PublicCallsOnly)
        val groOn = groAllowed && caps and QN_CAP_GRO != 0 && calls.udpSetGro(fd) == 1
        return MadeSocket.Ready(
            fd = fd,
            family = family,
            local = keyAt(block.address + QN_SPEC_LOCAL),
            grantedSend = block.getInt(QN_SPEC_GRANTED_SND).toLong(),
            grantedReceive = block.getInt(QN_SPEC_GRANTED_RCV).toLong(),
            caps = caps,
            groOn = groOn,
        )
    } finally {
        block.free()
    }
}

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

    override fun reopen(): Reopened =
        when (val refusal = link.reopen()) {
            null -> Reopened.SameEndpoint
            else -> Reopened.Refused(refusal)
        }

    override fun closeSecond() = Unit
}
