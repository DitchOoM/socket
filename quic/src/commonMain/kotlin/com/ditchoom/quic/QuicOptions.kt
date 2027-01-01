package com.ditchoom.quic

import com.ditchoom.buffer.ByteCount
import com.ditchoom.buffer.bytes
import com.ditchoom.outcome.Value
import com.ditchoom.quic.trace.QuicTraceCapture
import com.ditchoom.quic.tuning.CongestionControl
import com.ditchoom.quic.tuning.FlowControl
import com.ditchoom.quic.tuning.HandshakePacing
import com.ditchoom.quic.tuning.InitialCongestionWindow
import com.ditchoom.quic.tuning.Pacing
import com.ditchoom.quic.tuning.UdpBatching
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.transport.tls.ApplicationProtocol
import kotlin.jvm.JvmInline
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

/**
 * When a **server** connection may send its CONNECTION_CLOSE after the connection handler returns.
 * Exhaustive — `when` requires handling both cases.
 *
 * RFC 9000 §10.2: once an endpoint sends CONNECTION_CLOSE it enters the closing state and transmits
 * nothing else — including retransmissions. Closing the instant the handler returns therefore makes
 * the last reply *unreliable*: if the datagram carrying it is dropped in flight, the connection that
 * owed the retransmission no longer exists, and the peer's read ends cleanly over data it never got.
 * That is close-after-write truncation, and it is silent — the reply looks sent from both
 * sides of the API.
 */
sealed interface QuicCloseLinger {
    /**
     * Send CONNECTION_CLOSE as soon as the handler returns.
     *
     * Correct only when nothing the handler wrote still needs delivering — a connection that replied
     * nothing, or one whose protocol carries its own acknowledgement. Anything else risks truncation.
     */
    data object Immediate : QuicCloseLinger

    /**
     * Hold the CONNECTION_CLOSE until the connection ends on its own, or at most [bound].
     *
     * The connection keeps running while it lingers: quiche's loss timers stay armed on the driver
     * loop, so a dropped reply datagram is retransmitted exactly as it would be mid-session. The wait
     * ends the moment the connection closes — in practice the peer's own
     * CONNECTION_CLOSE, which is the end-to-end evidence that it read what we sent (a peer that has
     * the reply stops needing us and says so), or an idle timeout.
     *
     * [bound] is what keeps a peer that simply vanished from pinning a server connection: when it
     * elapses the close goes out anyway. It is a ceiling, not a delay — a well-behaved exchange
     * finishes in about a round trip and never approaches it.
     */
    @Value
    class UntilPeerDone private constructor(
        val bound: Duration,
    ) : QuicCloseLinger {
        /** What [of] made: the linger, or the refusal of a bound that is not positive. */
        sealed interface Made {
            /** [linger] is the linger asked for. */
            @Value
            class Ok(
                val linger: UntilPeerDone,
            ) : Made

            /** The bound was zero or below; [given] is what was asked for. [Immediate] is no wait. */
            @Value
            class NotPositive(
                val given: Duration,
            ) : Made
        }

        companion object {
            /** The linger of [bound], or [Made.NotPositive]. */
            fun of(bound: Duration): Made = if (bound.isPositive()) Made.Ok(UntilPeerDone(bound)) else Made.NotPositive(bound)
        }
    }

    /**
     * Hold the CONNECTION_CLOSE until the peer has acknowledged everything the connection wrote on its
     * streams — every byte and every FIN — or until the connection ends on its own, whichever comes first.
     * It waits at most ten seconds, and a write after the close is refused at once.
     *
     * It returns as soon as delivery is done: the limit is a cap for a peer that stops acknowledging,
     * not a delay. A peer that stops reading is such a peer: what was written past its flow-control window
     * waits here until it reads, also what a cancelled stream block wrote.
     */
    data object UntilAcked : QuicCloseLinger

    companion object {
        /** The default: [UntilAcked]. */
        val Default: QuicCloseLinger = UntilAcked
    }
}

/**
 * A datagram queue's high-water mark: a length above zero. A queue that holds nothing could never carry a datagram, so there is no
 * such value: [of] answers [Made.NotPositive] for it.
 */
@JvmInline
value class DatagramQueueLength private constructor(
    /** The length in datagrams, above zero. */
    val datagrams: Int,
) {
    /** What [of] made: the length, or the refusal of one that is none. */
    sealed interface Made {
        /** [length] is the length asked for. */
        @Value
        class Ok(
            val length: DatagramQueueLength,
        ) : Made

        /** The length was zero or below; [given] is what was asked for. */
        @Value
        class NotPositive(
            val given: Int,
        ) : Made
    }

    companion object {
        /** The length of [datagrams], or [Made.NotPositive]. */
        fun of(datagrams: Int): Made = if (datagrams > 0) Made.Ok(DatagramQueueLength(datagrams)) else Made.NotPositive(datagrams)
    }
}

/** How many connections a server keeps for its application to accept: a count above zero, as a server that kept none could offer none. */
@JvmInline
value class AcceptQueueLength private constructor(
    /** The length in connections, above zero. */
    val connections: Int,
) {
    /** What [of] made: the length, or the refusal of one that is none. */
    sealed interface Made {
        /** [length] is the length asked for. */
        @Value
        class Ok(
            val length: AcceptQueueLength,
        ) : Made

        /** The length was zero or below; [given] is what was asked for. */
        @Value
        class NotPositive(
            val given: Int,
        ) : Made
    }

    companion object {
        /** 1,024 connections. */
        val Default: AcceptQueueLength = AcceptQueueLength(1_024)

        /** The length of [connections], or [Made.NotPositive]. */
        fun of(connections: Int): Made = if (connections > 0) Made.Ok(AcceptQueueLength(connections)) else Made.NotPositive(connections)
    }
}

/**
 * The bounds of a connection's RFC 9221 datagram queues, carried by [DatagramSupport.Enabled].
 *
 * Both queues are bounded. A full receive queue drops its **oldest** datagram for the newest, so a
 * slow receiver loses old datagrams rather than growing memory without bound; a full send queue does
 * what [overflow] says. These are WebTransport's four datagram knobs, its two high-water marks and two
 * maximum ages, beside the overflow rule.
 */
@Value
class DatagramOptions private constructor(
    /** The receive queue's high-water mark: datagrams kept for a receiver; past it the oldest is dropped and counted. */
    val recvQueueLen: Int,
    /**
     * The send queue's high-water mark: datagrams queued to be sent, those already handed to the QUIC stack for its next
     * packets included; past it [overflow] decides. The core engine refuses a depth below 3.
     */
    val sendQueueLen: Int,
    /** What a send does when the send queue is at its high-water mark. */
    val overflow: DatagramOverflow,
    /** How long a datagram may wait in the send queue; one older when it reaches the head is dropped and counted. */
    val outgoingMaxAge: DatagramMaxAge,
    /** How long a received datagram may wait for a receiver; one older when it would be delivered is dropped and counted. */
    val incomingMaxAge: DatagramMaxAge,
) {
    /** These options with a receive queue of [length] datagrams. */
    fun withRecvQueueLen(length: DatagramQueueLength): DatagramOptions =
        DatagramOptions(length.datagrams, sendQueueLen, overflow, outgoingMaxAge, incomingMaxAge)

    /** These options with a send queue of [length] datagrams. */
    fun withSendQueueLen(length: DatagramQueueLength): DatagramOptions =
        DatagramOptions(recvQueueLen, length.datagrams, overflow, outgoingMaxAge, incomingMaxAge)

    /** These options doing [rule] when a send finds the send queue full. */
    fun withOverflow(rule: DatagramOverflow): DatagramOptions =
        DatagramOptions(recvQueueLen, sendQueueLen, rule, outgoingMaxAge, incomingMaxAge)

    /** These options dropping a queued outgoing datagram older than [age]. */
    fun withOutgoingMaxAge(age: DatagramMaxAge): DatagramOptions =
        DatagramOptions(recvQueueLen, sendQueueLen, overflow, age, incomingMaxAge)

    /** These options dropping a received datagram older than [age] when it would be delivered. */
    fun withIncomingMaxAge(age: DatagramMaxAge): DatagramOptions =
        DatagramOptions(recvQueueLen, sendQueueLen, overflow, outgoingMaxAge, age)

    companion object {
        /** Receive queue 1024, send queue 128, new datagrams refused when it is full, no age limit. */
        val Default: DatagramOptions =
            DatagramOptions(1024, 128, DatagramOverflow.RefuseNew, DatagramMaxAge.Unbounded, DatagramMaxAge.Unbounded)
    }
}

/**
 * How long a connection may go without receiving anything before it ends (RFC 9000 §10.1, `max_idle_timeout`). What passes on the network counts, not
 * what the application does: reading bytes that already arrived does not put the end off, as the peer cannot see it and ends too. A keep-alive does.
 * What had arrived is read after the end all the same.
 */
sealed interface IdleTimeout {
    /** The connection ends after [duration] without receiving a packet. [duration] is positive: [of] refuses any other. */
    @Value
    class After private constructor(
        val duration: Duration,
    ) : IdleTimeout {
        /** What [of] made: the timeout, or the refusal of a duration that is not positive. */
        sealed interface Made {
            /** [timeout] is the timeout asked for. */
            @Value
            class Ok(
                val timeout: After,
            ) : Made

            /** The duration was zero or below; [given] is what was asked for. [Never] is the unbounded timeout. */
            @Value
            class NotPositive(
                val given: Duration,
            ) : Made
        }

        companion object {
            /** The timeout of [duration], or [Made.NotPositive]. */
            fun of(duration: Duration): Made = if (duration.isPositive()) Made.Ok(After(duration)) else Made.NotPositive(duration)

            internal fun fixed(duration: Duration): After = After(duration)
        }
    }

    /**
     * The connection never ends for being idle; the peer's own idle timeout still applies.
     *
     * With [Never] on both ends a connection whose path went silent, or whose socket failed with no network to open another on
     * ([ClientMigration.WhenPossible]), lives until the application closes it. It does not poll meanwhile: its tries for a new path grow
     * further apart up to one every few minutes, and only news of the network makes it try sooner.
     */
    data object Never : IdleTimeout
}

/**
 * Whether an idle connection sends an ack-eliciting packet (a PING) to reset both peers' idle timers (RFC 9000 §10.1.2),
 * so it stays alive past [QuicOptions.idleTimeout] with no application traffic.
 */
sealed interface KeepAlivePolicy {
    /** No PING is sent for being idle. */
    data object Off : KeepAlivePolicy

    /**
     * A PING after [interval] with nothing sent or received, on the connection's own timer. [interval] is positive. When
     * [QuicOptions.idleTimeout] is [IdleTimeout.After] and [interval] is not shorter than it, the connect or serve is
     * refused with [QuicRefusal.Option.KeepAlive.NotBelowIdleTimeout]. A peer whose own idle timeout is shorter ends the connection at that
     * (RFC 9000 §10.1), so half of the peer's timeout is the interval when it is less than [interval].
     */
    @Value
    class Every private constructor(
        val interval: Duration,
    ) : KeepAlivePolicy {
        /** What [of] made: the policy, or the refusal of an interval that is not positive. */
        sealed interface Made {
            /** [policy] is the policy asked for. */
            @Value
            class Ok(
                val policy: Every,
            ) : Made

            /** The interval was zero or below; [given] is what was asked for. [Off] is no keepalive. */
            @Value
            class NotPositive(
                val given: Duration,
            ) : Made
        }

        companion object {
            /** The policy of [interval], or [Made.NotPositive]. */
            fun of(interval: Duration): Made = if (interval.isPositive()) Made.Ok(Every(interval)) else Made.NotPositive(interval)
        }
    }
}

/** Whether a connection carries unreliable DATAGRAM frames (RFC 9221). */
sealed interface DatagramSupport {
    /** No datagrams: `max_datagram_frame_size` is not advertised and no datagram queue exists. */
    data object Disabled : DatagramSupport

    /** Datagrams are carried: `max_datagram_frame_size` is advertised and the queues are bounded by [options]. */
    @Value
    class Enabled(
        val options: DatagramOptions = DatagramOptions.Default,
    ) : DatagramSupport
}

/** Whether a connection's QUIC traffic is recorded for deterministic replay, as the engine reads it: [QuicOptions.withReplay] turns it on. */
@InternalQuicApi
sealed interface Tracing {
    /** Nothing is recorded. */
    data object Off : Tracing

    /** The traffic of each connection is recorded onto the sink [capture] mints for it. */
    @Value
    class Captured(
        val capture: QuicTraceCapture,
    ) : Tracing
}

/**
 * What a QUIC client ([QuicClientOptions]) and a QUIC server ([QuicServerOptions]) both set: a function that reads these takes either. Each starts at
 * its own `Default` and is changed by the `with` functions, each answering a new value of the same type. The application
 * protocols are not here: a connect or a bind takes its [Alpn]. What every transport has is in
 * [com.ditchoom.transport.TransportConfig] alone: the memory, how long a stream's read and write wait, the time a connect has, the network
 * monitor.
 */
@OptIn(ExperimentalMultipathApi::class)
sealed interface QuicOptions {
    /** The protocols this endpoint offers, set by the connect or bind from its [Alpn]. */
    @InternalQuicApi
    val applicationProtocols: List<ApplicationProtocol>

    /** Flow control limits. */
    val flowControl: FlowControl

    /**
     * Congestion control algorithm and per-algorithm options. [CongestionControl.Bbr2] by default: it holds
     * its rate through the occasional loss of a delayed path, where CUBIC can stay at a few megabytes of
     * window for seconds. [CongestionControl.Cubic] costs fewer retransmits on a shallow bottleneck queue.
     */
    val congestionControl: CongestionControl

    /** Send pacing configuration. */
    val pacing: Pacing

    /**
     * How long the connection may go without receiving before it ends: 2 minutes by default. The smaller of both ends' limits holds (RFC 9000 section 10.1),
     * so a longer one needs both ends to name it. Each end counts from the last packet it received, not from the last one it sent: with a limit
     * of 30 s, a gap of about 25 s in which nothing arrives can be enough to end a connection whose peer still sends.
     *
     * A peer that vanished without a close is held as long, with the memory of its connection: a server with many of those names a shorter limit
     * ([withIdleTimeout]). A handshake that does not finish has its own limit ([handshakePolicy]), and a close waits by [closeLinger].
     */
    val idleTimeout: IdleTimeout

    /**
     * Whether an idle connection pings to stay alive. [KeepAlivePolicy.Off] by default. The two settings are independent
     * values, so the order of `withKeepAlive` and `withIdleTimeout` never matters; a connect or a serve whose
     * [KeepAlivePolicy.Every] interval is not shorter than its [IdleTimeout.After] duration is refused with
     * [QuicRefusal.Option.KeepAlive.NotBelowIdleTimeout].
     */
    val keepAlive: KeepAlivePolicy

    /**
     * When a connection may send its CONNECTION_CLOSE after a close with [QuicError.NoError] — see
     * [QuicCloseLinger]. Defaults to [QuicCloseLinger.Default] (linger until the peer has acknowledged
     * everything written), so a reply that is slow or lost on the wire is still delivered instead of
     * dying with the connection.
     *
     * It applies to every such close, a client's and a server's: the end of a connection's block, however the block ended
     * without an error (it returned, it was cancelled, or it threw with the finishing rule), and the close of each connection at
     * server shutdown. It waits at most ten seconds (or the [QuicCloseLinger.UntilPeerDone] bound); server shutdown waits that
     * long plus one second. A close the application asks for with a time of its own (`close(code, reason, within)`) keeps that time.
     */
    val closeLinger: QuicCloseLinger

    /**
     * The largest UDP payload (bytes) this endpoint receives and sends, advertised to the peer. From 1200 (RFC 9000) to
     * 9000, a jumbo frame's, which is all the core receives. A connect or serve outside that range is refused with
     * [QuicRefusal.Option.MaxUdpPayload.TooSmall] or [QuicRefusal.Option.MaxUdpPayload.TooLarge]. The core endpoint
     * discovers its path's MTU: where the path's interface carries more than an Ethernet frame (a LAN with jumbo frames,
     * loopback), it advertises and probes for that interface's MTU less the IP and UDP headers instead, up to 9000.
     *
     * The default, 1452, is the payload an Ethernet frame carries over IPv6 (1500 less 40 and 8), and what quic-go
     * advertises. The core never sends it unprobed: it starts at 1200 and probes up to this size, so a path that carries
     * less settles lower instead of losing datagrams.
     */
    val maxUdpPayloadSize: ByteCount

    /** The congestion window a connection starts with. */
    val initialCongestionWindow: InitialCongestionWindow

    /**
     * Number of connection IDs the endpoint is willing to maintain (RFC 9000 §5.1.1,
     * `active_connection_id_limit`). Must be >= 2 for active migration: the peer issues up to this
     * many NEW_CONNECTION_ID frames, and migrating to a new path consumes one spare destination CID.
     *
     * ## What the spare pool is, and when it binds
     * The spares a client holds are `min(this, the peer's limit) - 1` — quiche issues no more source
     * CIDs than the lower of the two advertise — so against a peer at 4 a client at 8 holds three. The
     * pool binds in one situation: a handoff away from a path that is already dead. On a live path each
     * migration retires its old CID and the peer replaces it over the path still carrying traffic, so a
     * connection migrates indefinitely even at the RFC minimum of 2. When the old path is dark that
     * round trip cannot happen and nothing is replenished.
     *
     * An unanswered probe keeps its socket and its CID, and a retry from the same local address probes
     * that path again with the same CID (RFC 9000 §9.5 forbids reuse only across local addresses). A
     * retry binds a fresh socket, spending a spare, only while at least one more stays in reserve for a
     * handoff to another link. So a dead-link handoff probes for as long as the connection lives at any
     * limit, and a larger pool buys fresh 4-tuples for its first retries, not more retries.
     *
     * ## What raising it costs
     * Nothing is preallocated: quiche treats this as a cap (`Slab::with_capacity(1)` for the path
     * table, `VecDeque::with_capacity(1)` for the CID deque), so unused headroom is free. What it does
     * do is size `max_concurrent_paths` from the same value — quiche's own comment is "do not allocate
     * more than the number of active CIDs" — so this is one number for two ceilings, and each recorded
     * path carries its own congestion and loss state. Since these options configure servers as well as
     * clients, the ceiling applies per accepted connection too. As a server's option it is the
     * spare pool of every client that connects, so there is no reason to lower it below 4.
     */
    val activeConnectionIdLimit: Long

    /** Whether the path MTU is probed above [maxUdpPayloadSize]: [PmtuDiscovery.Off] by default. */
    val pmtuDiscovery: PmtuDiscovery

    /** Whether GREASE values are sent (RFC 8701, RFC 9287): [Grease.Sent] by default. */
    val grease: Grease

    /** Whether the connection carries unreliable datagrams (RFC 9221). [DatagramSupport.Disabled] by default. */
    val datagrams: DatagramSupport

    /**
     * Deterministic-replay trace capture (RFC_DETERMINISTIC_SIMULATION.md §5). [Tracing.Off] by default. With
     * [Tracing.Captured] each connection's QUIC traffic — and, with [QuicTraceCapture.networkObservations], the
     * stream of the config's network monitor — is recorded onto the sink its capture mints, for replay through the
     * sim harness.
     */
    @InternalQuicApi
    val trace: Tracing

    /** Whether the connection offers its peer several paths at once (RFC 10069): [QuicMultipath.Off] by default. */
    @ExperimentalMultipathApi
    val multipath: QuicMultipath

    /** How the run-to-completion core retransmits the handshake before it is confirmed. */
    val handshakePacing: HandshakePacing

    /**
     * How long one connection's handshake may take before that connection ends, on a client and on a server.
     * [com.ditchoom.transport.TransportConfig.connectTimeout] is the other limit, a client's only: the whole connect, from the name's
     * lookup through every address tried until one of them completed its handshake. A connect ends at the first of the two that passes.
     */
    val handshakePolicy: HandshakePolicy

    /** How many datagrams one system call of the run-to-completion core's sockets may carry. */
    val udpBatching: UdpBatching

    /** Which streams the peer may open, and how many of each at once: the stream limits this endpoint advertises. */
    val incomingStreams: IncomingStreams

    /** The application error codes the library resets a stream with when it must do so itself. */
    val abortCodes: QuicAbortCodes

    /** These options offering [applicationProtocols]: set by the connect or bind from its [Alpn], not by a caller. */
    @InternalQuicApi
    fun withApplicationProtocols(applicationProtocols: List<ApplicationProtocol>): QuicOptions

    /** This value with [flowControl]. */
    fun withFlowControl(flowControl: FlowControl): QuicOptions

    /** This value with [congestionControl]. */
    fun withCongestionControl(congestionControl: CongestionControl): QuicOptions

    /** This value with [pacing]. */
    fun withPacing(pacing: Pacing): QuicOptions

    /** This value with [idleTimeout]. */
    fun withIdleTimeout(idleTimeout: IdleTimeout): QuicOptions

    /** This value with [keepAlive]. */
    fun withKeepAlive(keepAlive: KeepAlivePolicy): QuicOptions

    /** This value with [closeLinger]. */
    fun withCloseLinger(closeLinger: QuicCloseLinger): QuicOptions

    /** This value with [maxUdpPayloadSize]. */
    fun withMaxUdpPayloadSize(maxUdpPayloadSize: ByteCount): QuicOptions

    /** This value with [initialCongestionWindow]. */
    fun withInitialCongestionWindow(initialCongestionWindow: InitialCongestionWindow): QuicOptions

    /** This value with [activeConnectionIdLimit]. */
    fun withActiveConnectionIdLimit(activeConnectionIdLimit: Long): QuicOptions

    /** This value with [pmtuDiscovery]. */
    fun withPmtuDiscovery(pmtuDiscovery: PmtuDiscovery): QuicOptions

    /** This value with [grease]. */
    fun withGrease(grease: Grease): QuicOptions

    /** This value with [datagrams]. */
    fun withDatagrams(datagrams: DatagramSupport): QuicOptions

    /**
     * This value, recording each connection's QUIC traffic onto the sink [capture] mints for it, so that a run can be replayed. There is no way to
     * take a recording off again: keep the value from before.
     */
    @ExperimentalSansIoApi
    fun withReplay(capture: QuicTraceCapture): QuicOptions

    /** This value with [multipath]. */
    @ExperimentalMultipathApi
    fun withMultipath(multipath: QuicMultipath): QuicOptions

    /** This value with [handshakePacing]. */
    fun withHandshakePacing(handshakePacing: HandshakePacing): QuicOptions

    /** This value with [handshakePolicy]. */
    fun withHandshakePolicy(handshakePolicy: HandshakePolicy): QuicOptions

    /** This value with [udpBatching]. */
    fun withUdpBatching(udpBatching: UdpBatching): QuicOptions

    /** This value with [incomingStreams]. */
    fun withIncomingStreams(incomingStreams: IncomingStreams): QuicOptions

    /** This value with [abortCodes]. */
    fun withAbortCodes(abortCodes: QuicAbortCodes): QuicOptions
}

/** The values both roles have, copied as a whole for each `with`. */
@OptIn(ExperimentalMultipathApi::class)
internal data class SharedQuicOptions(
    val applicationProtocols: List<ApplicationProtocol>,
    val flowControl: FlowControl,
    val congestionControl: CongestionControl,
    val pacing: Pacing,
    val idleTimeout: IdleTimeout,
    val keepAlive: KeepAlivePolicy,
    val closeLinger: QuicCloseLinger,
    val maxUdpPayloadSize: ByteCount,
    val initialCongestionWindow: InitialCongestionWindow,
    val activeConnectionIdLimit: Long,
    val pmtuDiscovery: PmtuDiscovery,
    val grease: Grease,
    val datagrams: DatagramSupport,
    val trace: Tracing,
    val multipath: QuicMultipath,
    val handshakePacing: HandshakePacing,
    val handshakePolicy: HandshakePolicy,
    val udpBatching: UdpBatching,
    val incomingStreams: IncomingStreams,
    val abortCodes: QuicAbortCodes,
) {
    companion object {
        val Default: SharedQuicOptions =
            SharedQuicOptions(
                applicationProtocols = emptyList(),
                flowControl = FlowControl.Default,
                congestionControl = CongestionControl.Bbr2,
                pacing = Pacing.Unlimited,
                idleTimeout = IdleTimeout.After.fixed(2.minutes),
                keepAlive = KeepAlivePolicy.Off,
                closeLinger = QuicCloseLinger.Default,
                maxUdpPayloadSize = 1452.bytes,
                initialCongestionWindow = InitialCongestionWindow.EngineDefault,
                activeConnectionIdLimit = 8,
                pmtuDiscovery = PmtuDiscovery.Off,
                grease = Grease.Sent,
                datagrams = DatagramSupport.Disabled,
                trace = Tracing.Off,
                multipath = QuicMultipath.Off,
                handshakePacing = HandshakePacing.Adaptive(),
                handshakePolicy = HandshakePolicy.Bounded(10.seconds),
                udpBatching = UdpBatching.Newest,
                incomingStreams = IncomingStreams.ByRole,
                abortCodes = QuicAbortCodes.Default,
            )
    }
}
