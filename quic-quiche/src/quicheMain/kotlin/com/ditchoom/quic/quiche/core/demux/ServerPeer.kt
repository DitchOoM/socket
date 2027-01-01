package com.ditchoom.quic.quiche.core.demux

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.io.Clocks
import com.ditchoom.io.datagram.PeerKey
import com.ditchoom.io.loop.Counter
import com.ditchoom.io.loop.LoopOnly
import com.ditchoom.io.loop.LoopPort
import com.ditchoom.io.loop.pool.MemoryHold
import com.ditchoom.quic.quiche.EnvironmentSetting
import com.ditchoom.quic.quiche.QuicRole
import com.ditchoom.quic.quiche.QuicheConfig
import com.ditchoom.quic.quiche.core.conn.ChainSource
import com.ditchoom.quic.quiche.core.conn.Conn
import com.ditchoom.quic.quiche.core.conn.ConnAddress
import com.ditchoom.quic.quiche.core.conn.ConnMemory
import com.ditchoom.quic.quiche.core.conn.ConnSide
import com.ditchoom.quic.quiche.core.conn.ConnSink
import com.ditchoom.quic.quiche.core.conn.FlightSize
import com.ditchoom.quic.quiche.core.conn.Ledgers
import com.ditchoom.quic.quiche.core.conn.LoopMemory
import com.ditchoom.quic.quiche.core.conn.SlotRules
import com.ditchoom.quic.quiche.core.conn.buildConn
import com.ditchoom.quic.quiche.core.conn.nameQlog
import com.ditchoom.quic.quiche.core.life.ConnEnd
import com.ditchoom.quic.quiche.core.life.QuicheConnRef
import com.ditchoom.quic.quiche.core.observe.ConnCounts
import com.ditchoom.quic.quiche.core.observe.ConnFacts
import com.ditchoom.quic.quiche.core.sched.Entrant
import com.ditchoom.quic.quiche.core.sched.LoopWork
import com.ditchoom.quic.quiche.core.sched.SendPort
import com.ditchoom.quic.quiche.core.time.LoopClock
import com.ditchoom.quic.quiche.core.time.QuicheTime
import com.ditchoom.quic.quiche.core.udp.Addressed
import com.ditchoom.quic.quiche.core.udp.NativeBytes
import com.ditchoom.quic.quiche.nameTrafficSecretsLog
import com.ditchoom.quic.quiche.trace.TraceCapture
import com.ditchoom.quic.session.QuicSessionId
import com.ditchoom.sansio.PassCounter
import com.ditchoom.sansio.Watch
import com.ditchoom.sansio.Where
import com.ditchoom.transport.LinkNames
import com.ditchoom.udp.EncodedSockAddr
import kotlinx.coroutines.Runnable

/** What [PeerMemory.of] answers. */
internal sealed interface PeerMemoryTake {
    class Taken(
        val memory: PeerMemory,
    ) : PeerMemoryTake

    /** The factory made memory without an address; nothing is kept. */
    data object NotNative : PeerMemoryTake
}

/**
 * The native memory one accepted connection holds of its own, from the server's factory, freed once it is released:
 * only its ALPN scratch. Datagram copies and flight payload live in the loop's [LoopMemory], shared by every peer.
 */
internal class PeerMemory private constructor(
    val alpn: NativeBytes,
) {
    fun free() = alpn.free()

    companion object {
        fun of(factory: BufferFactory): PeerMemoryTake =
            when (val taken = NativeBytes.of(factory.allocate(MAX_ALPN.bytes))) {
                is Addressed.Native -> PeerMemoryTake.Taken(PeerMemory(taken.bytes))
                is Addressed.NotAddressable -> PeerMemoryTake.NotNative
            }

        private const val MAX_ALPN = 255
    }
}

/** What every connection a server accepts is built with: shared by all of them. */
internal class ServerParts(
    val rules: SlotRules,
    val factory: BufferFactory,
    val flight: FlightSize,
    /** The copy slots and flight arena every connection on the server's loop shares. */
    val shared: LoopMemory,
    val port: LoopPort<LoopWork, ConnEnd>,
    val socket: SendPort,
    val clock: LoopClock,
    /** Whose clock libquiche reads on the server's loop. */
    val time: QuicheTime,
    val loopEntrant: Entrant,
    val config: QuicheConfig,
    /** The socket's bound address as quiche reads it, and as a key. */
    val local: EncodedSockAddr,
    val localKey: PeerKey,
    /** The clocks the server's connections read: their ages, traces and notes. */
    val clocks: Clocks,
    /** Who the server's connections tell their facts to, and the loop's pass count those facts carry. */
    val observe: Watch = Watch.Off,
    val passes: PassCounter = PassCounter(),
    /** The listener's tallies: every connection it accepts is counted in them. */
    val ledgers: Ledgers,
    /** Whether the handshake copies the client's chain out of quiche, for the check that judges it. */
    val clientChain: ChainSource = ChainSource.NotAsked,
)

/**
 * One accepted connection, ready to be built once the edge hands over its sink and capture. Used once: [build] wraps
 * the sink in the handshake count [Admission] bounds.
 */
internal class ConnBuild(
    private val parts: ServerParts,
    private val q: QuicheConnRef,
    private val address: ConnAddress,
    private val memory: PeerMemory,
    private val inProgress: Counter,
) {
    /** Where the connection copies the negotiated ALPN; the edge reads it at establishment. */
    val alpn: PlatformBuffer get() = memory.alpn.owner

    /** Whether the connection's handshake completed, for the demux once it ended. */
    val handshake = HandshakeMark()

    /** The name the connection's facts, and what runs on it, share. */
    val link: Where.Link = if (parts.observe is Watch.On) LinkNames.next("quic") else Where.Link("quic")

    /** Names the connection's TLS key log before quiche reads its first datagram. */
    fun nameTrafficSecretsLog(
        capture: TraceCapture,
        directory: EnvironmentSetting,
        session: QuicSessionId,
    ) = q.api.nameTrafficSecretsLog(q.handle, capture, QuicRole.Server, directory) { session }

    /** The connection, its qlog named before quiche reads its first datagram. */
    fun build(
        sink: ConnSink,
        capture: TraceCapture,
        session: QuicSessionId,
    ): Conn {
        val facts = ConnFacts.of(parts.observe, link, parts.passes)
        return buildConn(
            rules = parts.rules,
            q = q,
            side = ConnSide.Server(parts.clientChain),
            address = address,
            memory = ConnMemory(parts.shared, parts.factory, memory.alpn),
            flight = parts.flight,
            capture = capture,
            qlog = q.api.nameQlog(q.handle, capture, QuicRole.Server, session, parts.clocks.wall),
            port = parts.port,
            socket = parts.socket,
            clock = parts.clock,
            time = parts.time,
            sink = HandshakeSink(sink, inProgress, handshake),
            loopEntrant = parts.loopEntrant,
            counts = ConnCounts(facts),
            ledger = parts.ledgers.conns,
        )
    }
}

/**
 * The local address an accepted connection's quiche reads: the socket's bound address, which the server owns, or the
 * address the connection's first datagram arrived on, which the connection owns.
 */
internal sealed interface ConnLocal {
    class Bound(
        val sockAddr: EncodedSockAddr,
        val key: PeerKey,
    ) : ConnLocal

    class Arrived(
        val sockAddr: EncodedSockAddr,
        val key: PeerKey,
    ) : ConnLocal
}

internal val ConnLocal.sockAddr: EncodedSockAddr
    get() =
        when (this) {
            is ConnLocal.Bound -> sockAddr
            is ConnLocal.Arrived -> sockAddr
        }

internal val ConnLocal.key: PeerKey
    get() =
        when (this) {
            is ConnLocal.Bound -> key
            is ConnLocal.Arrived -> key
        }

/** Frees the sockaddr if the connection owns it. */
internal fun ConnLocal.free() =
    when (this) {
        is ConnLocal.Bound -> Unit
        is ConnLocal.Arrived -> sockAddr.free()
    }

/** The routes of the ids an accepted connection has from its start. */
internal sealed interface FirstRoutes {
    /** Not routed yet, or no longer. */
    data object None : FirstRoutes

    /** The connection's [own] id, and the id its client [chose]: Initials that name either are for it. */
    class Chosen(
        val own: Route<ServerPeer>,
        val chose: Route<ServerPeer>,
    ) : FirstRoutes

    /**
     * The connection's [own] id, which a Retry gave its client, and the id the client [left] for it: an Initial that names
     * that one is a copy sent before the Retry was read, and for nobody.
     */
    class Retried(
        val own: Route<ServerPeer>,
        val left: Route<ServerPeer>,
    ) : FirstRoutes
}

/** Whether a peer is in its demux's list. */
internal enum class Listing { Listed, Unlisted }

/**
 * One accepted connection on a server's loop: the connection, its routes, its place in the demux's list, and what
 * frees its memory once quiche's is freed. Loop thread only.
 */
@LoopOnly
internal class ServerPeer(
    val conn: Conn,
    memory: PeerMemory,
    peerAddress: EncodedSockAddr,
    local: ConnLocal,
    opened: Opened,
    claim: MemoryHold<*>.Claim,
    /** Whether the connection's handshake completed. */
    val handshake: HandshakeMark,
    /** The address its first Initial came from. */
    val from: PeerKey,
) {
    /** What arrives for it while it waits for an accept. */
    val arrivals: WaitingBytes = opened.arrivals
    var routes: FirstRoutes = FirstRoutes.None
        private set
    private val spares = ArrayList<Route<ServerPeer>>(0)
    var listing = Listing.Unlisted
        private set

    /** Where the peer is in its demux's list, while [listing] is [Listing.Listed]. */
    var index = 0
        private set

    /** Runs on the thread that freed quiche's memory: the connection's own memory, the edge's part, the server's claim on its hold. */
    val freed =
        Runnable {
            memory.free()
            peerAddress.free()
            local.free()
            opened.freed.run()
            claim.release()
        }

    fun routed(by: FirstRoutes) {
        routes = by
    }

    /** A spare id handed to this peer's connection routes here until it ends. */
    fun routedSpare(route: Route<ServerPeer>) {
        spares.add(route)
    }

    /** [route] was one of this peer's spare ids: it is forgotten, and true; false for any other route. */
    fun unroutedSpare(route: Route<ServerPeer>): Boolean = spares.remove(route)

    /** Hands [each] every spare id's route, once: they go with the connection. */
    fun spareRoutes(each: (Route<ServerPeer>) -> Unit) {
        spares.forEach(each)
        spares.clear()
    }

    fun listedAt(at: Int) {
        listing = Listing.Listed
        index = at
    }

    fun unlisted() {
        listing = Listing.Unlisted
        routes = FirstRoutes.None
    }
}

/** Adds [peer] at the end of [this], its demux's list of the connections it serves. */
internal fun ArrayList<ServerPeer>.list(peer: ServerPeer) {
    peer.listedAt(size)
    add(peer)
}

/** Takes [peer] out of [this], its demux's list, by moving the last one into its place: the order is not kept. */
internal fun ArrayList<ServerPeer>.unlist(peer: ServerPeer) {
    when (peer.listing) {
        Listing.Listed -> {
            val last = removeAt(size - 1)
            if (last !== peer) {
                this[peer.index] = last
                last.listedAt(peer.index)
            }
        }
        Listing.Unlisted -> Unit
    }
    peer.unlisted()
}
