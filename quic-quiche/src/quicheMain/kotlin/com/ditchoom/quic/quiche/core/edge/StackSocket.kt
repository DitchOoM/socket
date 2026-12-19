package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.datagram.GrantedSocketBuffers
import com.ditchoom.io.datagram.LinkWaits
import com.ditchoom.io.loop.SocketRef
import com.ditchoom.io.loop.notPolledRef
import com.ditchoom.quic.QuicCloseCircumstance
import com.ditchoom.quic.quiche.NativeSocketRefusal
import com.ditchoom.quic.quiche.PathKey
import com.ditchoom.quic.quiche.core.loop.LoopIo
import com.ditchoom.quic.quiche.core.loop.Readiness
import com.ditchoom.quic.quiche.core.loop.SlabMade
import com.ditchoom.quic.quiche.core.loop.SlabSource
import com.ditchoom.quic.quiche.core.loop.SocketOwnership
import com.ditchoom.quic.quiche.core.ready.IoLane
import com.ditchoom.quic.quiche.core.ready.SocketRefs
import com.ditchoom.quic.quiche.core.udp.DatagramBatchIo
import com.ditchoom.quic.quiche.core.udp.Granted
import com.ditchoom.quic.quiche.core.udp.GrantedBuffers
import com.ditchoom.quic.quiche.core.udp.GroRequest
import com.ditchoom.quic.quiche.core.udp.IoDrops
import com.ditchoom.quic.quiche.core.udp.LentDrops
import com.ditchoom.quic.quiche.core.udp.NativeBytes
import com.ditchoom.quic.quiche.core.udp.NativeIo
import com.ditchoom.quic.quiche.core.udp.NativeOpened
import com.ditchoom.quic.quiche.core.udp.NativeSocket
import com.ditchoom.quic.quiche.core.udp.PeerKeys
import com.ditchoom.quic.quiche.core.udp.SendFrom
import com.ditchoom.quic.quiche.core.udp.SocketBuffers
import com.ditchoom.quic.quiche.core.udp.SocketPeer
import com.ditchoom.quic.quiche.core.udp.SocketReport
import com.ditchoom.quic.quiche.core.udp.listenerTable
import com.ditchoom.quic.quiche.isWildcard
import com.ditchoom.quic.quiche.link.LinkSlabFailed
import com.ditchoom.quic.quiche.link.ReceiveSlab
import com.ditchoom.quic.tuning.UdpBatching

/**
 * A socket opened for a loop, on that loop's stack: a JDK channel beside the loop's receive views, or a `qnet` socket
 * beside the loop's receive records, or a client's Network.framework connection, which reports its own readiness; or a
 * channel the caller lent, which rides any stack. Each variant carries what only its own stack has, so a socket of one
 * stack can never be put on a loop of another.
 */
internal sealed interface StackSocket {
    class Jdk(
        val socket: JdkSocket,
        val loop: LoopIo.Jdk,
        val bound: SocketBound,
    ) : StackSocket

    class Native(
        val socket: NativeSocket,
        val loop: LoopIo.Native,
        val bound: SocketBound,
    ) : StackSocket

    /** A client's socket on the native stack that is a link of the platform's engine (epoll), watched by its descriptor. */
    class Linked(
        val socket: LinkedSocket,
        val loop: LoopIo.Native,
        val bound: SocketBound,
    ) : StackSocket

    class Network(
        val socket: NwSocket,
        /** The local address the connection's path leaves from. */
        val local: PathKey,
    ) : StackSocket

    /**
     * A channel the caller lent, on any loop's stack: no poller watches it and the core never closes it. [local] is the
     * address the caller bound; its io's slots come from [factory], and what it drops is counted in [drops].
     */
    class Lent(
        val channel: LentChannel,
        val peers: LentPeers,
        val local: PathKey,
        val factory: BufferFactory,
        val drops: LentDrops = LentDrops(),
    ) : StackSocket
}

/** This socket's granted buffers, bound to [port], with what the kernel and its own io drop. */
internal fun StackSocket.report(port: Int): SocketReport = SocketReport(granted(), port, io = ioDrops())

/** Whose this socket is, as its connection's or listener's close and statistics see it. */
internal fun StackSocket.hold(): ChannelHold =
    when (this) {
        is StackSocket.Jdk, is StackSocket.Native, is StackSocket.Linked, is StackSocket.Network -> ChannelHold.Owned
        is StackSocket.Lent -> ChannelHold.Lent(channel.claim, drops)
    }

/** What this socket's own io drops: counted for a lent channel, the kernel's alone otherwise. */
internal fun StackSocket.ioDrops(): IoDrops =
    when (this) {
        is StackSocket.Jdk, is StackSocket.Native, is StackSocket.Linked, is StackSocket.Network -> IoDrops.Kernel
        is StackSocket.Lent -> IoDrops.Lent(drops)
    }

/** Who owns this socket: the loop, or the caller who lent it. */
internal fun StackSocket.ownership(): SocketOwnership =
    when (this) {
        is StackSocket.Jdk, is StackSocket.Native, is StackSocket.Linked, is StackSocket.Network -> SocketOwnership.Owned
        is StackSocket.Lent -> SocketOwnership.Lent
    }

/** Where a socket was bound, and the buffer sizes the operating system granted it. */
internal class SocketBound(
    val local: PathKey,
    val granted: GrantedBuffers,
)

internal fun StackSocket.local(): PathKey =
    when (this) {
        is StackSocket.Jdk -> bound.local
        is StackSocket.Native -> bound.local
        is StackSocket.Linked -> bound.local
        is StackSocket.Network -> local
        is StackSocket.Lent -> local
    }

@OptIn(InternalIoApi::class)
internal fun StackSocket.granted(): Granted =
    when (this) {
        is StackSocket.Jdk -> Granted.Reported(bound.granted)
        is StackSocket.Native -> Granted.Reported(bound.granted)
        is StackSocket.Linked ->
            when (socket.opened.granted) {
                is GrantedSocketBuffers.Granted -> Granted.Reported(bound.granted)
                // A Network.framework connection says nothing of its buffers: no sizes are reported for what the loop did not ask the kernel for.
                is GrantedSocketBuffers.NotReported -> Granted.NotReported
            }
        is StackSocket.Network, is StackSocket.Lent -> Granted.NotReported
    }

/** Closes a socket whose io never reached a loop: a setup that failed before its connection started. A lent one stays open. */
internal fun StackSocket.close() {
    when (this) {
        is StackSocket.Jdk -> closeJdkSocket(socket)
        is StackSocket.Native -> socket.cell.close { fd -> loop.shim.close(fd) }
        is StackSocket.Linked -> socket.opened.link.close()
        is StackSocket.Network -> closeNwSocket(socket)
        is StackSocket.Lent -> Unit
    }
}

/** When the loop reads this socket: when its poller says so, or every pass for one that reports by completion. */
internal fun StackSocket.readiness(): Readiness =
    when (this) {
        is StackSocket.Jdk, is StackSocket.Native -> Readiness.Polled
        is StackSocket.Linked ->
            socket.opened.link.waits
                .readiness()
        is StackSocket.Network, is StackSocket.Lent -> Readiness.EveryPass
    }

/** When the loop reads a link: when its poller says so, or every pass for one that calls back or reports by completion. */
@OptIn(InternalIoApi::class)
private fun LinkWaits.readiness(): Readiness =
    when (this) {
        is LinkWaits.Readiness, is LinkWaits.Channel -> Readiness.Polled
        is LinkWaits.Callbacks, is LinkWaits.Completions -> Readiness.EveryPass
    }

/** Whose socket an io serves: a client's connection, or a server's listener, whose sends a [SocketTable] routes. */
internal sealed interface SocketRole {
    /** A client's connection; [slabs] makes the block its socket receives into, if the socket is a link. */
    class Client(
        val slabs: SlabSource,
    ) : SocketRole

    /** A listener's, with a table of [slots]: its own and one per socket it may open beside itself. */
    class Server(
        val slots: Int,
        val slabs: SlabSource,
    ) : SocketRole
}

/** What makes the block a link of this role receives into. */
internal fun SocketRole.slabsOf(): SlabSource =
    when (this) {
        is SocketRole.Client -> slabs
        is SocketRole.Server -> slabs
    }

/** The loop's receive slab for a link of [role], or the connect's typed failure when the factory cannot make it. */
internal fun SocketRole.slab(): ReceiveSlab =
    when (val made = slabsOf().slab()) {
        is SlabMade.Made -> made.slab
        is SlabMade.Failed -> raise(Raised.Thrown(LinkSlabFailed(made.failure)), QuicCloseCircumstance.HandshakeFailed)
    }

/** A socket's batch io and the handles its loop's poller watches. */
internal class SocketIo(
    val io: DatagramBatchIo,
    val refs: SocketRefs,
)

/**
 * The io of [this] socket, serving [role], over the send batches in [sends] (the loop's batch first, then each caller
 * lane's, by lane). A server's socket keeps up to [maxPeersCached] reply addresses on the JDK stack, and the keys of
 * [peerSets] pairs of recent senders on the native stack. A socket that reports by completion calls [wake] when the loop has news to read.
 */
internal fun StackSocket.ioOf(
    sends: List<NativeBytes>,
    maxPeersCached: Int,
    peerSets: Int,
    role: SocketRole,
    wake: () -> Unit,
): SocketIo =
    when (this) {
        is StackSocket.Jdk -> jdkSocketIo(this, sends, maxPeersCached, role)
        is StackSocket.Native -> {
            val from =
                when (role) {
                    is SocketRole.Client -> SendFrom.Pair
                    is SocketRole.Server -> SendFrom.Table(socket.listenerTable(role.slots))
                }
            val native = NativeIo(loop.shim, socket, loop.sendRecords, loop.receiveRecords, PeerKeys(peerSets), sendFrom = from)
            SocketIo(native, SocketRefs(descriptorRef(native), secondDescriptorRef(native)))
        }
        is StackSocket.Linked -> {
            val link = socket.io(role.slab(), wake)
            SocketIo(link, SocketRefs(socket.links.watch { link.carryingWaits() }, socket.links.watch { link.secondWaits() }))
        }
        is StackSocket.Network -> nwSocketIo(this, wake)
        is StackSocket.Lent -> SocketIo(LentIo(channel, peers, factory, drops, wake), SocketRefs(notPolledRef(), notPolledRef()))
    }

/**
 * Opens a non-blocking UDP socket for a loop whose io is [io], bound to [bind] and, when [peer] is a peer, connected to
 * it. A native socket that cannot be opened fails the connect or the serve with its refusal; it never falls back to
 * the JDK.
 */
internal fun openStackSocket(
    io: LoopIo,
    memory: EdgeMemory,
    bind: PathKey,
    peer: SocketPeer,
    buffers: SocketBuffers,
    ceiling: UdpBatching,
    maxDatagrams: Int,
    lane: IoLane,
    pin: FirstPin = FirstPin.Default,
): StackSocket =
    when (io) {
        is LoopIo.Jdk -> openJdkSocket(io, bind, peer, buffers, pin)
        is LoopIo.Native ->
            when (val linked = openLinkedSocket(io, bind, peer, buffers, pin, lane)) {
                is LinkedOpen.Linked -> linked.socket
                is LinkedOpen.NotLinked -> openNativeSocket(io, memory, bind, peer, buffers, ceiling, maxDatagrams, pin)
            }
    }

/** Opens the core's own `qnet` socket for a loop on the native stack. */
private fun openNativeSocket(
    io: LoopIo.Native,
    memory: EdgeMemory,
    bind: PathKey,
    peer: SocketPeer,
    buffers: SocketBuffers,
    ceiling: UdpBatching,
    maxDatagrams: Int,
    pin: FirstPin,
): StackSocket.Native =
    when (
        val opened =
            NativeSocket.open(
                io.shim,
                memory.native(NativeSocket.SPEC_BYTES),
                bindKeyOf(bind, peer),
                peer,
                buffers.receiveBytes,
                buffers.sendBytes,
                ceiling,
                maxDatagrams,
                GroRequest.of(ceiling),
                pin.nativeNetwork(),
            )
    ) {
        is NativeOpened.Opened -> {
            val socket = opened.socket
            StackSocket.Native(
                socket,
                io,
                SocketBound(socket.local, GrantedBuffers(buffers, socket.grantedReceive, socket.grantedSend)),
            )
        }
        is NativeOpened.Refused ->
            raise(
                pin.nativeRefused(NativeSocketRefusal(opened.refusal)),
                QuicCloseCircumstance.HandshakeFailed,
            )
        is NativeOpened.LayoutMismatch ->
            raise(Raised.SpecLayoutRefused(opened.mismatch), QuicCloseCircumstance.HandshakeFailed)
    }

/**
 * An unconnected socket bound to the IPv4 wildcard listens on both families, as the JDK's channel does: it is opened as
 * an IPv6 wildcard socket that also takes IPv4.
 */
internal fun bindKeyOf(
    bind: PathKey,
    peer: SocketPeer,
): PathKey =
    when (peer) {
        is SocketPeer.Unconnected -> if (bind.isWildcard()) PathKey(6, bind.port, 0L, 0L) else bind
        is SocketPeer.Connected -> bind
    }

/** A JDK channel and the loop that reads it: made only on a JVM. */
internal expect class JdkSocket

/** Closes a JDK channel no io was made over. */
internal expect fun closeJdkSocket(socket: JdkSocket)

/** Opens a JDK channel for a loop on the JDK stack, pinned as [pin] says before it binds. */
internal expect fun openJdkSocket(
    io: LoopIo.Jdk,
    bind: PathKey,
    peer: SocketPeer,
    buffers: SocketBuffers,
    pin: FirstPin,
): StackSocket.Jdk

internal expect fun jdkSocketIo(
    socket: StackSocket.Jdk,
    sends: List<NativeBytes>,
    maxPeersCached: Int,
    role: SocketRole,
): SocketIo

/** The handle the poller watches for a native socket: its descriptor now, read again after a reopen. */
internal expect fun descriptorRef(io: NativeIo): SocketRef

/** The handle the poller watches for a native socket's second descriptor, read when it is added. */
internal expect fun secondDescriptorRef(io: NativeIo): SocketRef

/** A client's Network.framework connection: made only on Apple's Kotlin/Native targets. */
internal expect class NwSocket

/** Cancels a Network.framework connection no io was made over. */
internal expect fun closeNwSocket(socket: NwSocket)

internal expect fun nwSocketIo(
    socket: StackSocket.Network,
    wake: () -> Unit,
): SocketIo
