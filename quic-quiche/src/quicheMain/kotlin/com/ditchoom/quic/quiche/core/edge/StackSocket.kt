@file:Suppress("ktlint:standard:backing-property-naming") // `val _ =` drops an answer on purpose

package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.io.datagram.GrantedSocketBuffers
import com.ditchoom.io.datagram.LinkWaits
import com.ditchoom.io.datagram.PeerKey
import com.ditchoom.io.loop.notPolledRef
import com.ditchoom.quic.quiche.core.loop.Readiness
import com.ditchoom.quic.quiche.core.loop.SocketOwnership
import com.ditchoom.quic.quiche.core.loop.SocketRefs
import com.ditchoom.quic.quiche.core.udp.EndpointLinks
import com.ditchoom.quic.quiche.core.udp.Granted
import com.ditchoom.quic.quiche.core.udp.GrantedBuffers
import com.ditchoom.quic.quiche.core.udp.IoDrops
import com.ditchoom.quic.quiche.core.udp.LentDrops
import com.ditchoom.quic.quiche.core.udp.SocketReport
import com.ditchoom.quic.quiche.core.udp.SocketTicket
import com.ditchoom.quic.quiche.link.LinkLedger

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
        val local: PeerKey,
        val factory: BufferFactory,
        val drops: LentDrops = LentDrops(),
    ) : StackSocket

    /**
     * A link the caller made and keeps, which the loop reads and writes as it does its own: there is no pump and no copy between. [peer] is
     * the one peer of a client, or [PeerKey.Unknown] for a server, which hears every peer.
     */
    class Given(
        val link: GivenLink,
        val peer: PeerKey,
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
        is StackSocket.Given -> ChannelHold.Lent(link.claim, drops)
    }

/** What this socket's own io drops: counted for a lent channel, the kernel's alone otherwise. */
internal fun StackSocket.ioDrops(): IoDrops =
    when (this) {
        is StackSocket.Linked -> IoDrops.Kernel
        is StackSocket.Lent -> IoDrops.Lent(drops)
        is StackSocket.Given -> IoDrops.Lent(drops)
    }

/** Who owns this socket: the loop, or the caller who lent it. */
internal fun StackSocket.ownership(): SocketOwnership =
    when (this) {
        is StackSocket.Linked -> SocketOwnership.Owned
        is StackSocket.Lent, is StackSocket.Given -> SocketOwnership.Lent
    }

/** Where a socket was bound, and the buffer sizes the operating system granted it. */
internal class SocketBound(
    val local: PeerKey,
    val granted: GrantedBuffers,
)

internal fun StackSocket.local(): PeerKey =
    when (this) {
        is StackSocket.Linked -> bound.local
        is StackSocket.Lent -> local
        is StackSocket.Given -> link.local
    }

internal fun StackSocket.granted(): Granted =
    when (this) {
        is StackSocket.Linked ->
            when (socket.opened.granted) {
                is GrantedSocketBuffers.Granted -> Granted.Reported(bound.granted)
                // A Network.framework connection says nothing of its buffers: no sizes are reported for what the loop did not ask the kernel for.
                is GrantedSocketBuffers.NotReported -> Granted.NotReported
            }
        is StackSocket.Lent, is StackSocket.Given -> Granted.NotReported
    }

/** Closes a socket whose io never reached a loop: a setup that failed before its connection started. A lent one stays open. */
internal fun StackSocket.close() {
    when (this) {
        is StackSocket.Linked -> {
            val _ = socket.opened.link.close()
        }
        is StackSocket.Lent, is StackSocket.Given -> Unit
    }
}

/** When the loop reads this socket: when its poller says so, or every pass for one that calls back or reports by completion. */
internal fun StackSocket.readiness(): Readiness =
    when (this) {
        is StackSocket.Linked ->
            when (socket.opened.link.waits) {
                is LinkWaits.Readiness, is LinkWaits.Channel -> Readiness.Polled
                is LinkWaits.Callbacks, is LinkWaits.Completions -> Readiness.EveryPass
            }
        is StackSocket.Lent, is StackSocket.Given -> Readiness.EveryPass
    }

/** An endpoint's links and the handles its loop's poller watches. */
internal class SocketIo(
    val io: EndpointLinks,
    val refs: SocketRefs,
)

/**
 * The io of [this] socket, whose links are counted in [ledger], the tally of its client connect or its listener; a lent channel is the caller's
 * and is counted in none. A socket that reports by completion calls [wake] when the loop has news to read.
 */
internal fun StackSocket.ioOf(
    ledger: LinkLedger,
    wake: () -> Unit,
): SocketIo =
    when (this) {
        is StackSocket.Linked -> {
            val link = socket.io(ledger, wake)
            SocketIo(
                link,
                SocketRefs(
                    socket.links.watch { link.carryingWaits() },
                ) { ticket -> socket.links.watch { link.waitsOf(SocketTicket(ticket)) } },
            )
        }
        is StackSocket.Lent -> SocketIo(links(wake), SocketRefs(notPolledRef()) { notPolledRef() })
        is StackSocket.Given -> SocketIo(links(wake), SocketRefs(notPolledRef()) { notPolledRef() })
    }
