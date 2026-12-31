package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.address.AroundVpn
import com.ditchoom.buffer.ByteCount
import com.ditchoom.buffer.codec.DEFAULT_MAX_FRAME_BYTES
import com.ditchoom.io.Clocks
import com.ditchoom.io.Deadline
import com.ditchoom.io.datagram.PeerKey
import com.ditchoom.quic.QuicClientOptions
import com.ditchoom.quic.quiche.QuicheApi
import com.ditchoom.quic.quiche.QuicheConn
import com.ditchoom.quic.quiche.RefusedInHandshake
import com.ditchoom.quic.quiche.core.conn.FlightSize
import com.ditchoom.quic.quiche.core.conn.HandshakeRule
import com.ditchoom.quic.quiche.core.conn.KeptTicket
import com.ditchoom.quic.quiche.core.conn.Ledgers
import com.ditchoom.quic.quiche.core.conn.MismatchResponse
import com.ditchoom.quic.quiche.core.conn.Offer
import com.ditchoom.quic.quiche.core.conn.SendsAccess
import com.ditchoom.quic.quiche.core.conn.TokenHome
import com.ditchoom.quic.quiche.core.loop.Readiness
import com.ditchoom.quic.quiche.core.loop.RunningLoop
import com.ditchoom.quic.quiche.core.path.Silence
import com.ditchoom.quic.quiche.core.sched.HandlerChoice
import com.ditchoom.quic.quiche.core.sched.Hurry
import com.ditchoom.quic.quiche.core.time.LoopClock
import com.ditchoom.quic.quiche.core.udp.EndpointLinks
import com.ditchoom.quic.quiche.core.udp.SocketPin
import com.ditchoom.quic.quiche.trace.TraceCapture
import com.ditchoom.quic.session.QuicSessionId
import com.ditchoom.sansio.SystemEntropy
import com.ditchoom.sansio.Watch
import com.ditchoom.sansio.Where
import com.ditchoom.transport.network.IntoVpn
import com.ditchoom.transport.network.Spread
import com.ditchoom.transport.network.StandbySource
import kotlinx.coroutines.CoroutineScope

/** The quiche handle a connect made, kept with what it needs to be built on the loop. */
internal class ClientWiring(
    val api: QuicheApi,
    val handle: QuicheConn,
    /** The connection's session: its first source id, which names its qlog and key log. */
    val session: QuicSessionId,
    val options: QuicClientOptions,
    /** What the connection says of a server that its handshake refuses. */
    val refused: RefusedInHandshake,
    val memory: EdgeMemory,
    val running: RunningLoop,
    val socket: StackSocket,
    val wrapIo: (EndpointLinks) -> EndpointLinks,
    val peer: PeerKey,
    val readPolicy: Deadline,
    val writePolicy: Deadline,
    val scope: CoroutineScope,
    val flight: FlightSize,
    val handshake: HandshakeRule,
    /** What a handshake whose sends were all refused says about the app's access, settled on the setup lane. */
    val access: SendsAccess,
    /** What the connection reads the time from: the loop's own clock. */
    val clock: LoopClock,
    /**
     * When the loop reads the socket: polled on a loop thread; every pass for a socket that reports by completion, or on a
     * loop a test drives on virtual time.
     */
    val readiness: Readiness = Readiness.Polled,
    /** Where the ids the connection hands its peer for a new path are drawn from. */
    val ids: SystemEntropy = SystemEntropy.shared,
    /** The session ticket offered before the first flight, and whether that flight waits for 0-RTT. */
    val offer: Offer = Offer.NoTicket,
    /** Where the ticket the server issues is kept for the next connection to it. */
    val tickets: ClientTicketHome,
    /** What [offer] took from the stores (ticket, token), which goes back if the connection never sends. */
    val kept: KeptTicket = KeptTicket.None,
    /** Where the NEW_TOKEN token the server issues is kept for the next connection to it. */
    val tokens: TokenHome = TokenHome.NotKept,
    /** What the connection does with a send time on a clock the loop does not read. */
    val mismatch: MismatchResponse = MismatchResponse.Unpaced,
    /** The clocks the connection's ages, waits and trace read: its connect's. */
    val clocks: Clocks,
    /** The connection's trace: the connect makes it once, to judge its options before any socket opens; [memory] lets go of it. */
    val capture: TraceCapture = TraceCapture.Off,
    /** Whether the connection judges its path's silence ([silenceOf]). */
    val silence: Silence,
    /** How long the connection's pauses between its tries are: by its own name, so that clients that lost one server together drift apart. */
    val spread: Spread = Spread.ofConnection(session.hex),
    /** What the connect knows of the network it opened its socket on. */
    val openedOn: OpenedOn = OpenedOn.Unknown,
    /** Where the connection's standby link comes from, while it is asked to keep one. */
    val standby: StandbySource = StandbySource.None,
    /** Whether its sockets may go around a VPN. */
    val around: AroundVpn,
    /** When it moves into a VPN that came up beside it. */
    val into: IntoVpn = IntoVpn.WhenBetter,
    /** Which networks it may be on: what tells that a VPN came up beside the one it is on. */
    val routes: SocketRoutes = SocketRoutes.OfTheSystem,
    /** How the connect's socket is pinned: to a radio's network under a pinned policy, else to none. */
    val pin: SocketPin = SocketPin.Default,
    /** What the connection sees of its network, frozen as it ends. */
    val sight: NetworkSight = NetworkSight.Unobserved,
    /** Which threads run the connection's stream handlers and receivers. */
    val handlers: HandlerChoice = HandlerChoice.Auto,
    /** What the connection's streams keep unread, and the largest message their `receive` takes by default. */
    val maxFrameBytes: ByteCount = DEFAULT_MAX_FRAME_BYTES,
    /** Who the connection tells its facts to, and the name they carry: nobody, unless the connect was observed. */
    val observe: Watch = Watch.Off,
    val link: Where.Link = Where.Link("quic"),
    /** The tallies of the endpoint this connection belongs to: its sockets and its connections are counted in them. */
    val ledgers: Ledgers,
    /** Who hears that the network answered with port unreachable: the address race of the connect, or nobody. */
    val hurry: Hurry = Hurry.Nobody,
)
