@file:OptIn(InternalIoApi::class, InternalSocketApi::class, InternalDatagramLoopApi::class, InternalQnetApi::class)

package com.ditchoom.udp

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.deterministic
import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.datagram.DatagramLink
import com.ditchoom.io.datagram.DatagramRefusal
import com.ditchoom.io.datagram.LinkGroupReach
import com.ditchoom.io.datagram.LinkWaits
import com.ditchoom.outcome.Value
import com.ditchoom.transport.InternalSocketApi
import com.ditchoom.transport.NetworkBinding
import com.ditchoom.transport.NetworkPin
import com.ditchoom.transport.datagram.close
import com.ditchoom.transport.datagram.told
import com.ditchoom.udp.natives.InternalQnetApi
import com.ditchoom.udp.natives.QnetBinding
import com.ditchoom.udp.natives.QnetCalls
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
 * On Android a [NetworkPin.Handle], and on a desktop JVM a [NetworkPin.Interface], pins the socket to that network before it binds (a pin the
 * platform refuses is [DatagramRefusal.Pin.Refused]).
 *
 * What it does not do, and says so when asked: any other [NetworkBinding] ([DatagramRefusal.Pin.Unpinnable]).
 * What each datagram tells and what a send may ask is the link's [com.ditchoom.sansio.LinkInfo].
 *
 * Memory comes from [factory], which must give native memory (as [BufferFactory.deterministic] does): the link's scratch is made
 * from it, and the blocks lent to a pass must be from a factory of the same kind. A factory that gives managed memory is refused at
 * [open] ([DatagramRefusal.LinkRefusal.Broken.Unsupported]).
 */
@InternalDatagramLoopApi
class QnetDatagramEngine(
    private val calls: QnetCalls,
    private val factory: BufferFactory = BufferFactory.deterministic(),
) : DatagramEngine {
    private val sockets = BoundSocketCalls(calls)
    private val limits = InterfaceLimits { sockets.readInterfaceMtus(factory) }

    /** Which binding carries this engine's calls. */
    val binding: QnetBinding get() = calls.binding

    override fun open(spec: LinkSpec): Opened = openSocket(spec).told(spec)

    override fun openWithoutWaiting(spec: LinkSpec): Opening = Opening.Settled(open(spec))

    override fun networkChanged() = limits.changed()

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
        return openQnetLink(sockets, factory, spec, limits) {
            if (DualStackPorts.ofThisHost == DualStackPorts.HeldInIpv6Alone && spec.bind.isDualStack() && spec.peering == Peering.AnyPeer) {
                makeDualStackOnDarwin(spec, spec.bind.address().port)
            } else {
                makeSocket(sockets, factory, spec, spec.bind)
            }
        }
    }

    private fun makeDualStackOnDarwin(
        spec: LinkSpec,
        wanted: Int,
    ): MadeSocket =
        drawnFromIpv4Table(
            wanted,
            probe = { port ->
                when (val probe = makeSocket(sockets, factory, probed(port), probed(port).bind)) {
                    is MadeSocket.Failed -> Ipv4Table.Refused(probe.refusal)
                    is MadeSocket.Ready -> {
                        sockets.close(probe.fd)
                        Ipv4Table.Free(probe.local.port)
                    }
                }
            },
            refused = { MadeSocket.Failed(it) },
            inUse = { it is MadeSocket.Failed && it.refusal == DatagramRefusal.Address.InUse },
            bind = { makeSocket(sockets, factory, spec, LinkBind.Wildcard.of(WildcardStack.Dual).withPort(it)) },
        )

    private fun probed(port: Int): LinkSpec =
        LinkSpec
            .of(
                LinkBind.Wildcard.of(WildcardStack.V4).withPort(port),
                NetworkBinding.DefaultRoute,
            ).withBatching(UdpBatching.OneDatagramPerCall)

    companion object {
        /**
         * The engine over the library of this host, or the refusal that says why there is none: [QnetLoadRefusal.LibraryAbsent] names the
         * `udp-natives-<host>` artifact to add, [QnetLoadRefusal.NoQnetForHost] a platform (Windows) the library is not built for.
         */
        fun ofThisHost(factory: BufferFactory = BufferFactory.deterministic()): QnetEngineLoad =
            try {
                QnetEngineLoad.Ready(QnetDatagramEngine(qnetCallsOfThisRuntime(), factory))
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

/** What names a network to this runtime's sockets. */
internal enum class NetworksAre {
    /** Android: the handle of a `Network`. */
    Handles,

    /** A desktop JVM: an interface's index. */
    Interfaces,
}

internal expect val networksAre: NetworksAre

/** Whether qnet can open a socket on [binding]: on the default route, or on a network named as [by] says. */
internal fun pinnableByQnet(
    binding: NetworkBinding,
    by: NetworksAre = networksAre,
): Boolean =
    when (binding) {
        is NetworkBinding.DefaultRoute -> true
        is NetworkBinding.To ->
            when (binding.pin) {
                is NetworkPin.Handle -> by == NetworksAre.Handles
                is NetworkPin.Interface -> by == NetworksAre.Interfaces
                is NetworkPin.Kind -> false
            }
    }

/** [QnetSocketCalls] over the library's binding of this process, JNI or FFM. */
internal class BoundSocketCalls(
    private val calls: QnetCalls,
) : QnetSocketCalls {
    override fun layout(): Int = calls.specLayout()

    override fun openSocket(spec: Long): Int = calls.udpOpenSocket(spec)

    override fun capabilities(fd: Int): Int = calls.udpCapabilities(fd)

    override fun setGro(fd: Int): Int = calls.udpSetGro(fd)

    override fun setDontFragment(
        fd: Int,
        family: Int,
    ): Int = calls.udpSetDontFragment(fd, family)

    override fun setOption(
        fd: Int,
        family: Int,
        option: Int,
        value: Int,
    ): Int = calls.udpSetOption(fd, family, option, value)

    override fun group(
        fd: Int,
        change: Int,
        group: Long,
        source: Long,
        via: Int,
    ): Int = calls.udpGroup(fd, change, group, source, via)

    override fun interfaceMtus(
        out: Long,
        capacity: Int,
    ): Int = calls.interfaceMtus(out, capacity)

    override fun send(
        fd: Int,
        family: Int,
        mode: Int,
        base: Long,
        stride: Int,
        records: Long,
        count: Int,
        segments: Int,
    ): Long = calls.udpSend(fd, family, mode, base, stride, records, count, segments)

    override fun receive(
        fd: Int,
        mode: Int,
        records: Long,
        count: Int,
        size: Int,
    ): Long = calls.udpRecv(fd, mode, records, count, size)

    override fun receiveCoalesced(
        fd: Int,
        records: Long,
        count: Int,
        size: Int,
    ): Long = calls.udpRecvCoalesced(fd, records, count, size)

    override fun close(fd: Int): Int = calls.close(fd)
}

/** Android's Wi-Fi driver drops multicast unless the application holds a lock, and the system never says so. */
internal val platformGroupReach: LinkGroupReach =
    if (System.getProperty("java.vm.name") == "Dalvik") LinkGroupReach.NeedsMulticastLock else LinkGroupReach.Ready
