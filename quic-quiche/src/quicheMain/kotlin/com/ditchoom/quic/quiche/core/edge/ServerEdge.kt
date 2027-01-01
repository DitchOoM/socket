@file:OptIn(ExperimentalDatagramApi::class, com.ditchoom.transport.InternalSocketApi::class)

package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.address.IpAddress
import com.ditchoom.address.Port
import com.ditchoom.address.SocketAddress
import com.ditchoom.buffer.BufferFactory
import com.ditchoom.io.Clocks
import com.ditchoom.io.Deadline
import com.ditchoom.io.datagram.PeerFamily
import com.ditchoom.io.datagram.PeerKey
import com.ditchoom.quic.QuicConnectionIdentity
import com.ditchoom.quic.QuicServerOptions
import com.ditchoom.quic.QuicWireConnectionId
import com.ditchoom.quic.ownMigration
import com.ditchoom.quic.quiche.ClientChainTrust
import com.ditchoom.quic.quiche.EnvironmentSetting
import com.ditchoom.quic.quiche.HandlerStart
import com.ditchoom.quic.quiche.OfferHold
import com.ditchoom.quic.quiche.core.conn.HandshakeBound
import com.ditchoom.quic.quiche.core.conn.Ledgers
import com.ditchoom.quic.quiche.core.demux.AcceptedPeer
import com.ditchoom.quic.quiche.core.demux.ConnBuild
import com.ditchoom.quic.quiche.core.demux.Encoding
import com.ditchoom.quic.quiche.core.demux.Opened
import com.ditchoom.quic.quiche.core.demux.ServerHooks
import com.ditchoom.quic.quiche.core.observe.ServerCounts
import com.ditchoom.quic.quiche.encodeToNative
import com.ditchoom.quic.quiche.keyLogDirectory
import com.ditchoom.quic.quiche.toSocketAddress
import com.ditchoom.quic.quiche.trace.TraceCapture
import com.ditchoom.quic.quiche.trace.TraceMemory
import com.ditchoom.quic.quiche.trace.backIfThrows
import com.ditchoom.quic.quiche.trace.letGo
import com.ditchoom.quic.session.QuicSessionId
import com.ditchoom.sansio.Watch
import com.ditchoom.transport.BufferSeat
import com.ditchoom.transport.ExperimentalDatagramApi
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Runnable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlin.time.Duration.Companion.nanoseconds
import kotlin.time.TimeSource

/**
 * The caller-facing side of the connections a server accepts: each gets its own trace capture, whose factory runs off the
 * loop ([acceptedTraceCapture]), the same
 * [CoreConnection] a client uses, and is offered on [accepted] once its handshake completes or its client's 0-RTT is
 * accepted. Runs on the server's loop; nothing here blocks.
 */
internal class ServerEdge(
    private val options: QuicServerOptions,
    private val factory: BufferFactory,
    private val readPolicy: Deadline,
    private val writePolicy: Deadline,
    private val accepted: AcceptLine<CoreConnection>,
    private val counts: ServerCounts,
    /** Where accepted connections run application code: the offer, and their handlers. */
    private val seats: HandlerSeats,
    /** The clocks the connections it accepts are traced, watched and read on. */
    private val clocks: Clocks,
    /** Who the connections' facts go to: with a route for [com.ditchoom.transport.Buffers], each connection takes its memory through its own seat. */
    private val watch: Watch,
    /** The listener's tallies, which every connection it accepts is counted in. */
    private val ledgers: Ledgers,
    /** The server's part in its capture's memory, of which each connection gets one. */
    private val traces: TraceMemory,
    /** Who judges its clients' chains: a judge that answers after the handshake holds each connection back until it has. */
    private val clients: ClientChainTrust,
    /** How long a handshake may take: the judge's answer is part of it. */
    private val bound: HandshakeBound,
    /** Where a judge of a client's chain runs. */
    private val judges: CoroutineDispatcher,
) {
    private val marks: TimeSource get() = clocks.marks

    /** The key log directory the environment names, read once when the server is set up. */
    private val keyLogDirectory: EnvironmentSetting = keyLogDirectory()

    val hooks = ServerHooks(::encode, ::open)

    /** [key] as quiche reads it, in memory the accepted connection frees. */
    private fun encode(key: PeerKey): Encoding {
        if (key.family == PeerFamily.Unknown) return Encoding.Unencodable
        return Encoding.Encoded(key.encodeToNative(factory))
    }

    private fun open(
        peer: AcceptedPeer,
        build: ConnBuild,
    ): Opened {
        val capture = acceptedTraceCapture(options, marks, traces)
        return capture.backIfThrows { open(peer, build, capture) }
    }

    private fun open(
        peer: AcceptedPeer,
        build: ConnBuild,
        capture: TraceCapture,
    ): Opened {
        val id = hex(peer.scid0) + hex(peer.scid1)
        build.nameTrafficSecretsLog(capture, keyLogDirectory, QuicSessionId(id))
        val until = untilOf(bound)
        val kept = KeptChain()
        val edge =
            when (clients) {
                is ClientChainTrust.InHandshake ->
                    EdgeState(
                        build.alpn,
                        capture,
                        TicketHome.NoneCome,
                        ChainHome.NotKept,
                        watch = EdgeWatch(marks),
                        own = options.ownMigration(),
                    )
                is ClientChainTrust.AfterHandshake ->
                    EdgeState(
                        build.alpn,
                        capture,
                        TicketHome.NoneCome,
                        ChainHome.Kept(kept),
                        watch = EdgeWatch(marks),
                        own = options.ownMigration(),
                        hold = OfferHold.UntilJudged,
                    )
            }
        val conn = build.build(edge, capture, QuicSessionId(id))
        val scope = CoroutineScope(SupervisorJob())
        val seat = seats.seat(QuicSessionId(id))
        // The connection's own place at the server's memory when somebody observes Buffers: told right after its end.
        val memory = BufferSeat.of(factory, watch, build.link)
        val connection =
            CoreConnection(
                conn,
                edge,
                memory,
                remoteOf(peer.peer),
                QuicConnectionIdentity(QuicSessionId(id), QuicWireConnectionId.Known(id)),
                readPolicy,
                writePolicy,
                scope,
                seat,
                options.abortCodes,
                clocks = clocks,
                ledgers = ledgers,
            )
        val offer = ServerOffer(accepted, connection, counts)
        // The check only waits; the judge itself runs apart, off the loop, on `judges`: it may block, or wait on the platform.
        when (clients) {
            is ClientChainTrust.InHandshake -> Unit
            is ClientChainTrust.AfterHandshake ->
                scope.launch(Dispatchers.Unconfined, CoroutineStart.UNDISPATCHED) {
                    ClientCheck(edge, conn, kept, clients, until, judges).run()
                }
        }
        // Offered once established, or once its 0-RTT is accepted; a connection that ends first, or in the serve that
        // completed its handshake, is never offered. The decision is seen on the loop, with no hop; only then does the
        // connection get its lane.
        scope.launch(Dispatchers.Unconfined, CoroutineStart.UNDISPATCHED) {
            when (edge.start.first { it is HandlerStart.Decided }) {
                HandlerStart.Now -> offer.from(seat)
                HandlerStart.Never, HandlerStart.NotYet -> Unit
            }
        }
        return Opened(
            conn,
            offer.arrivals,
            Runnable {
                scope.cancel()
                offer.ended()
                capture.letGo()
            },
        )
    }

    /** The moment the handshake of a connection accepted now is bound by, or none. */
    private fun untilOf(bound: HandshakeBound): Until =
        when (bound) {
            is HandshakeBound.UntilClosed -> Until.Never(clocks)
            is HandshakeBound.Bounded -> Until.after(bound.nanos.nanoseconds, clocks)
        }

    private fun hex(word: Long): String {
        val out = StringBuilder(HEX_PER_WORD)
        for (shift in HEX_PER_WORD - 1 downTo 0) out.append(HEX[((word ushr (shift * BITS_PER_HEX)) and HEX_MASK).toInt()])
        return out.toString()
    }

    private companion object {
        const val HEX = "0123456789abcdef"
        const val HEX_PER_WORD = 16
        const val BITS_PER_HEX = 4
        const val HEX_MASK = 0xFL
    }

    /** The peer as a caller reads it; a key that names no address and port reads as the IPv4 wildcard. */
    private fun remoteOf(key: PeerKey): SocketAddress =
        if (key.port != 0 && key.family != PeerFamily.Unknown) {
            key.toSocketAddress()
        } else {
            // Port 0 is no Port, and neither is what a sockaddr of no family this library carries has: the wildcard on the lowest one.
            SocketAddress(IpAddress.V4(0), Port(Port.MIN))
        }
}
