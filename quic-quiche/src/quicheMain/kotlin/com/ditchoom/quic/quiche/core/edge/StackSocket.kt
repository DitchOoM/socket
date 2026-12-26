package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.datagram.GrantedSocketBuffers
import com.ditchoom.io.datagram.LinkWaits
import com.ditchoom.io.loop.notPolledRef
import com.ditchoom.quic.QuicCloseCircumstance
import com.ditchoom.quic.quiche.LinkSlabFailed
import com.ditchoom.quic.quiche.PathKey
import com.ditchoom.quic.quiche.core.loop.Readiness
import com.ditchoom.quic.quiche.core.loop.SlabMade
import com.ditchoom.quic.quiche.core.loop.SlabSource
import com.ditchoom.quic.quiche.core.loop.SocketOwnership
import com.ditchoom.quic.quiche.core.ready.SocketRefs
import com.ditchoom.quic.quiche.core.udp.DatagramBatchIo
import com.ditchoom.quic.quiche.core.udp.Granted
import com.ditchoom.quic.quiche.core.udp.GrantedBuffers
import com.ditchoom.quic.quiche.core.udp.IoDrops
import com.ditchoom.quic.quiche.core.udp.LentDrops
import com.ditchoom.quic.quiche.core.udp.SocketReport
import com.ditchoom.quic.quiche.link.LinkLedger
import com.ditchoom.quic.quiche.link.ReceiveSlab

/**
 * A socket opened for a loop, on that loop's stack: a link of the stack's datagram engine (qnet's, epoll, Network.framework and POSIX
 * sockets, or the JDK's channels), watched by the loop's poller or reporting by itself; or a channel the caller lent, which rides any
 * stack. Each variant carries what only its own kind has.
 */
internal sealed interface StackSocket {
    /** A client's socket, or a server's one any-peer socket, as a link of the loop's stack. */
    class Linked(
        val socket: LinkedSocket,
        val bound: SocketBound,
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
        is StackSocket.Linked -> ChannelHold.Owned
        is StackSocket.Lent -> ChannelHold.Lent(channel.claim, drops)
    }

/** What this socket's own io drops: counted for a lent channel, the kernel's alone otherwise. */
internal fun StackSocket.ioDrops(): IoDrops =
    when (this) {
        is StackSocket.Linked -> IoDrops.Kernel
        is StackSocket.Lent -> IoDrops.Lent(drops)
    }

/** Who owns this socket: the loop, or the caller who lent it. */
internal fun StackSocket.ownership(): SocketOwnership =
    when (this) {
        is StackSocket.Linked -> SocketOwnership.Owned
        is StackSocket.Lent -> SocketOwnership.Lent
    }

/** Where a socket was bound, and the buffer sizes the operating system granted it. */
internal class SocketBound(
    val local: PathKey,
    val granted: GrantedBuffers,
)

internal fun StackSocket.local(): PathKey =
    when (this) {
        is StackSocket.Linked -> bound.local
        is StackSocket.Lent -> local
    }

@OptIn(InternalIoApi::class)
internal fun StackSocket.granted(): Granted =
    when (this) {
        is StackSocket.Linked ->
            when (socket.opened.granted) {
                is GrantedSocketBuffers.Granted -> Granted.Reported(bound.granted)
                // A Network.framework connection says nothing of its buffers: no sizes are reported for what the loop did not ask the kernel for.
                is GrantedSocketBuffers.NotReported -> Granted.NotReported
            }
        is StackSocket.Lent -> Granted.NotReported
    }

/** Closes a socket whose io never reached a loop: a setup that failed before its connection started. A lent one stays open. */
internal fun StackSocket.close() {
    when (this) {
        is StackSocket.Linked -> socket.opened.link.close()
        is StackSocket.Lent -> Unit
    }
}

/** When the loop reads this socket: when its poller says so, or every pass for one that calls back or reports by completion. */
@OptIn(InternalIoApi::class)
internal fun StackSocket.readiness(): Readiness =
    when (this) {
        is StackSocket.Linked ->
            when (socket.opened.link.waits) {
                is LinkWaits.Readiness, is LinkWaits.Channel -> Readiness.Polled
                is LinkWaits.Callbacks, is LinkWaits.Completions -> Readiness.EveryPass
            }
        is StackSocket.Lent -> Readiness.EveryPass
    }

/** Whose socket an io serves: a client's connection, or a server's listener. */
internal sealed interface SocketRole {
    /** A client's connection; [slabs] makes the block its socket receives into. */
    class Client(
        val slabs: SlabSource,
        /** The endpoint's tally of open sockets, which this connection's links are counted in. */
        val ledger: LinkLedger,
    ) : SocketRole

    /** A listener's: one any-peer socket, receiving into the block [slabs] makes. */
    class Server(
        val slabs: SlabSource,
        /** The listener's tally of open sockets. */
        val ledger: LinkLedger,
    ) : SocketRole
}

/** The tally of open sockets every link of this role is counted in. */
internal fun SocketRole.ledgerOf(): LinkLedger =
    when (this) {
        is SocketRole.Client -> ledger
        is SocketRole.Server -> ledger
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
        is SlabMade.Failed -> raise(Raised.SocketRefused(LinkSlabFailed(made.failure)), QuicCloseCircumstance.HandshakeFailed)
    }

/** A socket's batch io and the handles its loop's poller watches. */
internal class SocketIo(
    val io: DatagramBatchIo,
    val refs: SocketRefs,
)

/**
 * The io of [this] socket, serving [role]. A socket that reports by completion calls [wake] when the loop has news to read.
 */
internal fun StackSocket.ioOf(
    role: SocketRole,
    wake: () -> Unit,
): SocketIo =
    when (this) {
        is StackSocket.Linked -> {
            val link = socket.io(role.slab(), role.ledgerOf(), wake)
            SocketIo(link, SocketRefs(socket.links.watch { link.carryingWaits() }, socket.links.watch { link.secondWaits() }))
        }
        is StackSocket.Lent -> SocketIo(LentIo(channel, peers, factory, drops, wake), SocketRefs(notPolledRef(), notPolledRef()))
    }
