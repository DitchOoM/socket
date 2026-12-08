package com.ditchoom.socket.quic

import com.ditchoom.socket.ApplicationProtocol
import com.ditchoom.socket.quic.trace.QuicTraceCapture
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/** Congestion control algorithm selection. Exhaustive — `when` requires handling all cases. */
sealed interface CongestionControl {
    data object Reno : CongestionControl

    data class Cubic(
        /** Enable HyStart++ for improved slow start exit (default: true). */
        val enableHystart: Boolean = true,
    ) : CongestionControl

    data object Bbr2 : CongestionControl
}

/** Send pacing configuration. Exhaustive — `when` requires handling all cases. */
sealed interface Pacing {
    /** Pacing disabled — packets sent as fast as the congestion window allows. */
    data object Disabled : Pacing

    /** Pacing enabled with no explicit rate limit (quiche default). */
    data object Unlimited : Pacing

    /** Pacing enabled with an explicit maximum rate. */
    data class Limited(
        /** Maximum send rate in bytes per second. */
        val maxBytesPerSec: Long,
    ) : Pacing {
        init {
            require(maxBytesPerSec > 0) { "maxBytesPerSec must be positive" }
        }
    }
}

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
    data class UntilPeerDone(
        val bound: Duration,
    ) : QuicCloseLinger {
        init {
            require(bound.isPositive()) { "close linger bound must be positive" }
        }
    }

    /**
     * Hold the CONNECTION_CLOSE until the peer has acknowledged everything the connection wrote on its
     * streams — every byte and every FIN — or until the connection ends on its own, whichever comes first.
     * On the core engine it waits at most ten seconds, and a write after the close is refused at
     * once; on the legacy driver, at most the connection's
     * [QuicOptions.idleTimeout].
     *
     * It returns as soon as delivery is done: the limit is a cap for a peer that stops acknowledging,
     * not a delay.
     */
    data object UntilAcknowledged : QuicCloseLinger

    companion object {
        /** The default: [UntilAcknowledged]. */
        val Default: QuicCloseLinger = UntilAcknowledged
    }
}

/** Flow control limits for a QUIC connection. */
data class FlowControl(
    /** Maximum data the peer may send across all streams (bytes). */
    val initialMaxData: Long = 10_485_760,
    /** Max data on a locally-initiated bidirectional stream (bytes). */
    val initialMaxStreamDataBidiLocal: Long = 1_048_576,
    /** Max data on a remotely-initiated bidirectional stream (bytes). */
    val initialMaxStreamDataBidiRemote: Long = 1_048_576,
    /** Max data on a unidirectional stream (bytes). */
    val initialMaxStreamDataUni: Long = 1_048_576,
    /**
     * The ceiling the connection-level receive window auto-tunes up to (bytes). The window starts at
     * [initialMaxData] and grows only while the peer keeps it full, so this is memory a connection can
     * commit, not memory it does commit. Credit is extended after half the window is consumed, so a path
     * sustains at most `maxConnectionWindow / 2` per round trip.
     */
    val maxConnectionWindow: Long = DEFAULT_MAX_CONNECTION_WINDOW,
    /**
     * The ceiling a stream's receive window auto-tunes up to (bytes), starting at the stream's initial
     * limit. A single stream sustains at most `maxStreamWindow / 2` per round trip, so the default
     * carries a 2.5 GbE link at 50 ms.
     */
    val maxStreamWindow: Long = DEFAULT_MAX_STREAM_WINDOW,
) {
    init {
        require(initialMaxData >= 0) { "initialMaxData must be non-negative" }
        require(initialMaxStreamDataBidiLocal >= 0) { "initialMaxStreamDataBidiLocal must be non-negative" }
        require(initialMaxStreamDataBidiRemote >= 0) { "initialMaxStreamDataBidiRemote must be non-negative" }
        require(initialMaxStreamDataUni >= 0) { "initialMaxStreamDataUni must be non-negative" }
        require(maxConnectionWindow > 0) { "maxConnectionWindow must be positive" }
        require(maxStreamWindow > 0) { "maxStreamWindow must be positive" }
    }

    companion object {
        /** 128 MiB: twice the stream ceiling, so two streams can run at their full window together. */
        const val DEFAULT_MAX_CONNECTION_WINDOW: Long = 128L * 1024 * 1024

        /** 64 MiB: half of it per round trip is 32 MiB, which fills 80 % of a 2.5 GbE link at 50 ms. */
        const val DEFAULT_MAX_STREAM_WINDOW: Long = 64L * 1024 * 1024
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
data class DatagramOptions(
    /** The receive queue's high-water mark: datagrams kept for a receiver; past it the oldest is dropped and counted. */
    val recvQueueLen: Int = 1024,
    /**
     * The send queue's high-water mark: datagrams queued to be sent, those already handed to the QUIC stack for its next
     * packets included; past it [overflow] decides. The core engine refuses a depth below 3.
     */
    val sendQueueLen: Int = 128,
    /** What a send does when the send queue is at its high-water mark. */
    val overflow: DatagramOverflow = DatagramOverflow.RefuseNew,
    /** How long a datagram may wait in the send queue; one older when it reaches the head is dropped and counted. */
    val outgoingMaxAge: DatagramMaxAge = DatagramMaxAge.Unbounded,
    /** How long a received datagram may wait for a receiver; one older when it would be delivered is dropped and counted. */
    val incomingMaxAge: DatagramMaxAge = DatagramMaxAge.Unbounded,
) {
    init {
        require(recvQueueLen > 0) { "recvQueueLen must be positive" }
        require(sendQueueLen > 0) { "sendQueueLen must be positive" }
    }
}

/** How long a connection may go without receiving anything before it ends (RFC 9000 §10.1, `max_idle_timeout`). */
sealed interface IdleTimeout {
    /** The connection ends after [duration] without receiving a packet. [duration] is positive. */
    data class After(
        val duration: Duration,
    ) : IdleTimeout {
        init {
            if (!duration.isPositive()) throw InvalidQuicOptionException(InvalidQuicOption.IdleTimeoutNotPositive(duration))
        }
    }

    /** The connection never ends for being idle; the peer's own idle timeout still applies. */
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
     * A PING after [interval] with nothing sent or received, on the connection's own timer. [interval] is positive and, when
     * [QuicOptions.idleTimeout] is [IdleTimeout.After], shorter than it.
     */
    data class Every(
        val interval: Duration,
    ) : KeepAlivePolicy {
        init {
            if (!interval.isPositive()) throw InvalidQuicOptionException(InvalidQuicOption.KeepAliveNotPositive(interval))
        }
    }
}

/** The congestion window a connection starts with. */
sealed interface InitialCongestionWindow {
    /** The QUIC engine's own initial window. */
    data object EngineDefault : InitialCongestionWindow

    /** A window of [packets] full-sized packets. [packets] is positive. */
    data class Packets(
        val packets: Long,
    ) : InitialCongestionWindow {
        init {
            if (packets <= 0) throw InvalidQuicOptionException(InvalidQuicOption.InitialCongestionWindowNotPositive(packets))
        }
    }
}

/** Whether a connection carries unreliable DATAGRAM frames (RFC 9221). */
sealed interface DatagramSupport {
    /** No datagrams: `max_datagram_frame_size` is not advertised and no datagram queue exists. */
    data object Disabled : DatagramSupport

    /** Datagrams are carried: `max_datagram_frame_size` is advertised and the queues are bounded by [options]. */
    data class Enabled(
        val options: DatagramOptions = DatagramOptions(),
    ) : DatagramSupport
}

/** Whether a connection's QUIC traffic is recorded for deterministic replay. */
sealed interface Tracing {
    /** Nothing is recorded. */
    data object Off : Tracing

    /** The traffic of each connection is recorded onto the sink [capture] mints for it. */
    data class Captured(
        val capture: QuicTraceCapture,
    ) : Tracing
}

/**
 * QUIC-specific transport configuration.
 *
 * Uses sealed interfaces for [congestionControl] and [pacing] so `when` expressions
 * are exhaustive — the compiler enforces handling every case.
 *
 * All fields have safe defaults per RFC 9000, but [applicationProtocols] must be specified
 * since QUIC mandates ALPN negotiation.
 */
data class QuicOptions(
    /**
     * Application-Layer Protocol Negotiation identifiers (RFC 7301) this endpoint offers. Must not be
     * empty.
     *
     * A client connection sending 0-RTT is the one exception: it offers exactly the protocol its session
     * speaks ([QuicResumption.ResumeWithEarlyData]), which this list must contain. So early bytes are
     * read under the protocol they were written for, whatever else is listed here.
     */
    val applicationProtocols: List<ApplicationProtocol>,
    /** Flow control limits. */
    val flowControl: FlowControl = FlowControl(),
    /**
     * Congestion control algorithm and per-algorithm options. [CongestionControl.Bbr2] by default: it holds
     * its rate through the occasional loss of a delayed path, where CUBIC can stay at a few megabytes of
     * window for seconds. [CongestionControl.Cubic] costs fewer retransmits on a shallow bottleneck queue.
     */
    val congestionControl: CongestionControl = CongestionControl.Bbr2,
    /** Send pacing configuration. */
    val pacing: Pacing = Pacing.Unlimited,
    /** How long the connection may go without receiving before it ends. */
    val idleTimeout: IdleTimeout = IdleTimeout.After(30.seconds),
    /**
     * Whether an idle connection pings to stay alive. [KeepAlivePolicy.Off] by default. An
     * [KeepAlivePolicy.Every] interval must be shorter than an [IdleTimeout.After] duration, or construction throws
     * [InvalidQuicOptionException] with [InvalidQuicOption.KeepAliveNotBelowIdleTimeout].
     */
    val keepAlive: KeepAlivePolicy = KeepAlivePolicy.Off,
    /**
     * Read deadline policy for every stream this connection opens or accepts (the stream's `readPolicy`,
     * which a read that names no policy uses). Defaults to
     * `false`: each stream's read is bounded to a fixed 15-second deadline per call — the
     * request/response shape.
     *
     * Set `true` for a **persistent** stream: one carrying a long-lived, continuously-framed protocol
     * (an MQTT-style session, a hand-rolled heartbeat channel) where data legitimately arrives at
     * irregular intervals and the stream has no natural "response" to bound a read by. Under the
     * `false` default such a stream's `read()` throws
     * [kotlinx.coroutines.TimeoutCancellationException] after 15 seconds of *stream-level* silence —
     * even while the connection itself is perfectly healthy. [idleTimeout] and [keepAlive]
     * govern the QUIC *connection*'s idle timer, which a keepalive PING resets indefinitely, but
     * neither one touches this per-stream read bound: a PING carries no stream data, so it never
     * counts as activity on any individual stream. The visible symptom is a connection that tears
     * itself down and redials on a fixed ~15s cadence regardless of [idleTimeout] /
     * [keepAlive] — indistinguishable, from the outside, from the connection idle-timing out
     * early.
     *
     * `true` switches every stream's *read* policy to "wait forever" instead, delegating liveness
     * entirely to the connection's own [idleTimeout] / [keepAlive]. The *write* deadline is
     * unaffected either way — still bounded to 15 seconds per call, matching the precedent already
     * set by the WebTransport streams (`socket-http3`): a write that cannot drain (the peer stopped
     * reading, flow control never reopens) is a real condition worth surfacing as an error, unlike a
     * read simply waiting for the next message on an otherwise-idle persistent stream.
     */
    val persistentStreams: Boolean = false,
    /**
     * What [QuicConnection.openStream] / [QuicConnection.openSendStream] do when the peer's stream limit
     * (`initial_max_streams`, then its latest MAX_STREAMS) is reached — see [StreamOpenPolicy].
     *
     * Defaults to [StreamOpenPolicy.UntilClosed]: the open suspends until the peer raises the limit,
     * the same back-pressure answer a stalled write gets, and fails only if the connection closes
     * meanwhile (with the connection's close reason). [StreamOpenPolicy.Bounded] caps the wait and then
     * fails with a [com.ditchoom.socket.SocketTimeoutException] carrying
     * [com.ditchoom.socket.TimeoutContext.StreamOpen], having consumed no stream id. Applies to both
     * roles: a server connection opening streams to its client waits on the client's limit the same way.
     */
    val streamOpenPolicy: StreamOpenPolicy = StreamOpenPolicy.UntilClosed,
    /**
     * When a connection may send its CONNECTION_CLOSE after a close with [QuicError.NoError] — see
     * [QuicCloseLinger]. Defaults to [QuicCloseLinger.Default] (linger until the peer has acknowledged
     * everything written), so a reply that is slow or lost on the wire is still delivered instead of
     * dying with the connection.
     *
     * On the core engine it applies to every such close, a client's and a server's, the close of each
     * connection at server shutdown included, and waits at most ten seconds (or the
     * [QuicCloseLinger.UntilPeerDone] bound); server shutdown waits that long plus one second. On the
     * legacy driver it applies only when a server's handler returns, bounded by [idleTimeout].
     */
    val closeLinger: QuicCloseLinger = QuicCloseLinger.Default,
    /**
     * The largest UDP payload (bytes) this endpoint receives and sends, advertised to the peer. From 1200 (RFC 9000) to
     * 9000, a jumbo frame's, which is all the core receives. A connect or serve outside that range is refused with
     * [QuicRefusal.Option.MaxUdpPayload.TooSmall] or [QuicRefusal.Option.MaxUdpPayload.TooLarge]. The core endpoint
     * discovers its path's MTU: where the path's interface carries more than an Ethernet frame (a LAN with jumbo frames,
     * loopback), it advertises and probes for that interface's MTU less the IP and UDP headers instead, up to 9000.
     */
    val maxUdpPayloadSize: Int = 1350,
    /** The congestion window a connection starts with. */
    val initialCongestionWindow: InitialCongestionWindow = InitialCongestionWindow.EngineDefault,
    /**
     * Whether — and by whom — this connection's local path may move (RFC 9000 §9). Defaults to
     * [MigrationPolicy.Automatic], because surviving a network change is the reason to run QUIC over TCP.
     *
     * One decision replacing the `disableActiveMigration` + `autoMigrateOnNetworkChange` pair, whose
     * fourth combination (advertise `disable_active_migration` *and* react to network changes) was a
     * contradiction the constructor resolved silently. See [MigrationPolicy]; [MigrationPolicy.Pinned]
     * also opens the path on one radio instead of the OS default network.
     */
    val migration: MigrationPolicy = MigrationPolicy.Automatic,
    /**
     * Which [com.ditchoom.network.NetworkMonitor] this connection observes — for
     * [MigrationPolicy.Automatic], for [NetworkAtClose], and for the trace's NET/NET_CAP
     * lines when [trace] asks for them. Resolved **once per connection** and shared by all three, so the
     * observation sequence they report indexes one stream rather than three unrelated ones.
     *
     * Defaults to [NetworkMonitorSource.ProcessDefault]. Supply [NetworkMonitorSource.Supplied] to
     * override per connection (a test double, or a pre-built Android monitor) — an injected monitor is
     * **owned by you**, nothing here closes it. To observe nothing, supply
     * [com.ditchoom.network.NetworkMonitor.AlwaysAvailable].
     */
    val networkMonitor: NetworkMonitorSource = NetworkMonitorSource.ProcessDefault,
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
    val activeConnectionIdLimit: Long = 8,
    /** Verify the peer's TLS certificate. */
    val verifyPeer: Boolean = true,
    /**
     * Trusted CA certificates (PEM, one `-----BEGIN CERTIFICATE-----` block per entry)
     * to pin as the accepted trust anchors instead of the default roots.
     *
     * Use this to talk to a server whose chain roots in a private CA (e.g. a local
     * test harness) without installing that CA into a system trust store.
     *
     * **Platform support:** every platform with a QUIC engine, Apple included, verifies the chain in
     * quiche's BoringSSL, and the anchors are loaded into it via
     * `quiche_config_load_verify_locations_from_file`. Each anchor must be a CA certificate
     * (`basicConstraints` `CA:TRUE`). Supplying anchors forces peer verification on (overriding
     * [verifyPeer] = false), so validation is real chain evaluation against the pinned anchors —
     * not a bypass.
     *
     * Empty (the default) verifies against the default roots: the JVM trust store (`cacerts`, or
     * `AndroidCAStore` on Android), the system CA bundle on Linux, `/etc/ssl/cert.pem` on macOS, and
     * on iOS/tvOS/watchOS the device's own trust store through Security.framework (MDM and user roots,
     * OS revocation) — or the bundled Mozilla roots, if [appleTrustSource] asks for them.
     */
    val trustedCaCertificatesPem: List<String> = emptyList(),
    /**
     * Pinned server **leaf**-certificate hashes (W3C WebTransport `serverCertificateHashes`). When
     * non-empty, the peer's TLS leaf certificate is accepted iff the hash of its DER encoding matches one
     * of these. Empty (the default) disables leaf-hash pinning. See [certificateHashVerification] for how
     * this combines with chain validation.
     *
     * Unlike [trustedCaCertificatesPem] (CA-anchor pinning), this pins the leaf itself, so it can
     * authenticate a self-signed or short-lived certificate with no CA — the canonical WebTransport use.
     * By default ([certificateHashVerification] = [CertificateHashVerification.HashOnly]) the hash match
     * is the sole trust check, matching the browser.
     *
     * Beyond the hash match, the W3C `serverCertificateHashes` certificate *constraints* (leaf validity
     * <= 14 days, currently within the validity window, ECDSA P-256 key) are enforced on every platform
     * that ships a QUIC engine — JVM/Android (`java.security`), Linux (BoringSSL), and macOS and iOS (a
     * shared structural DER walk, because Apple's only *portable* cert-validity API needs macOS 15 /
     * iOS 18 — above K/N's deployment floor — and the older `SecCertificateCopyValues` is macOS-only, so
     * neither can back a shared Apple implementation).
     * tvOS/watchOS and JS/wasmJs ship no QUIC engine, so nothing here is enforced on them:
     * `connect()` throws before a certificate exists. Branch on [serverCertificateConstraintSupport]
     * rather than on the platform to see what actually runs.
     *
     * **Every platform with a QUIC engine parses the pinned leaf's fields and enforces the
     * constraints**, so a pinned leaf whose hash matches can still be rejected with a
     * [com.ditchoom.socket.CertificateHashPinningException]:
     * `NotTemporallyValid` (expired or not yet valid), `ValidityPeriodTooLong` (validity > 14 days),
     * `UnsupportedPublicKey` (not ECDSA P-256 — including an EC key carrying explicit domain parameters
     * instead of a namedCurve OID, which the walk reads successfully and reports as *not* the named
     * P-256), or `CertificateParseFailed` for a leaf whose DER the shared walk cannot read at all — it
     * accepts the ordinary shapes but not, for example, a UTCTime without seconds or a GeneralizedTime
     * with fractional seconds or a numeric UTC offset. Confirm the pinned leaf is EC P-256, currently
     * valid, and issued for 14 days or less. Callers who pin no hashes are unaffected.
     */
    val serverCertificateHashes: List<CertificateHash> = emptyList(),
    /**
     * How [serverCertificateHashes] combines with ordinary chain validation. Ignored when
     * [serverCertificateHashes] is empty. Defaults to [CertificateHashVerification.HashOnly] (browser
     * parity — the leaf hash is the sole trust check); set [CertificateHashVerification.RequireBoth] to
     * additionally require the chain to validate (native-only, defense in depth for CA-issued leaves).
     */
    val certificateHashVerification: CertificateHashVerification = CertificateHashVerification.HashOnly,
    /** Enable Path MTU Discovery. */
    val enablePmtuDiscovery: Boolean = false,
    /**
     * **Server-side**: accept 0-RTT from resuming clients, and issue session tickets that permit it
     * (RFC 9001 §4.6.1). 0-RTT data can be replayed (RFC 8446 §8, RFC 9001 §9.2): a stream the client
     * opens early is [QuicStreamOrigin.Early], and its reads wait for the handshake to be confirmed
     * unless the handler marks it [replay-safe][QuicReceiveStream.markReplaySafe]. A datagram the client sends
     * as 0-RTT reaches no receive until the handshake completed, and none of a handshake that never does.
     * The handler itself starts once 0-RTT is accepted, so work it does before reading can run for a
     * replayed handshake too. It starts with the client's certificate the resumed session carries, the
     * one [verifyPeer] checked when the session's ticket was issued.
     *
     * Ignored for the client role, which asks for 0-RTT per connection through [resumption].
     */
    val enableEarlyData: Boolean = false,
    /** Enable GREASE (Generate Random Extensions And Sustain Extensibility). */
    val enableGrease: Boolean = true,
    /** Whether the connection carries unreliable datagrams (RFC 9221). [DatagramSupport.Disabled] by default. */
    val datagrams: DatagramSupport = DatagramSupport.Disabled,
    /**
     * Deterministic-replay trace capture (RFC_DETERMINISTIC_SIMULATION.md §5). [Tracing.Off] by default. With
     * [Tracing.Captured] each connection's QUIC traffic — and, with [QuicTraceCapture.recordNetworkObservations], the
     * connectivity stream [networkMonitor] resolves — is recorded onto the sink its capture mints, for replay through the
     * sim harness.
     */
    val trace: Tracing = Tracing.Off,
    /**
     * **Client-side**: the session this connection offers — [QuicResumption.None] for none of the
     * app's own (the connection then offers one [sessionStore] kept), or a ticket an earlier connection received,
     * resumed with ([QuicResumption.ResumeWithEarlyData]) or without ([QuicResumption.Resume]) 0-RTT data. The
     * handshake's answer is [QuicHandshakeFacts.resumption].
     *
     * Every attempt of a connect offers it, and a raced connect makes several — so a
     * [QuicResumption.ResumeWithEarlyData] block runs once per attempt. See its documentation.
     *
     * Ignored for the server role.
     */
    val resumption: QuicResumption = QuicResumption.None,
    /**
     * **Client-side, under [MigrationPolicy.Automatic]**: whether a second link is kept attached for a
     * dead path to move onto. Defaults to [StandbyLink.OnDemand]; [QuicConnection.changeStandbyLink] changes it while
     * the connection runs. A connect asking for [StandbyLink.KeepCellularReady] is refused with
     * [QuicRefusal.Platform.StandbyLinkNotHeld] where no standby link can be held (every platform but Android with a socket that
     * can be pinned) and under every [MigrationPolicy] but [MigrationPolicy.Automatic]. Ignored for the server role.
     */
    val standbyLink: StandbyLink = StandbyLink.OnDemand,
    /**
     * **Client-side**: verifiers consulted in order with the server's whole certificate chain after the
     * handshake and before the connection is handed to the caller; the first rejection fails the connect.
     * See [ServerCertVerifier]. Ignored for the server role.
     */
    val serverCertVerifiers: List<ServerCertVerifier> = emptyList(),
    /**
     * **Client-side, iOS/tvOS/watchOS**: where the trust anchors come from when [verifyPeer] is on and
     * [trustedCaCertificatesPem] pins none. Defaults to the device's own trust store
     * ([AppleTrustSource.SystemTrustStore], via Security.framework). Ignored on every other platform.
     */
    val appleTrustSource: AppleTrustSource = AppleTrustSource.SystemTrustStore,
    /** How the run-to-completion core retransmits the handshake before it is confirmed. */
    val handshakePacing: HandshakePacing = HandshakePacing.Adaptive(),
    /** How long the run-to-completion core lets a handshake take before the connection ends. */
    val handshakePolicy: HandshakePolicy = HandshakePolicy.Bounded(10.seconds),
    /** How many datagrams one system call of the run-to-completion core's sockets may carry. */
    val udpBatching: UdpBatching = UdpBatching.Newest,
    /**
     * **Client-side, run-to-completion core**: where the tickets servers issue are kept, so a reconnect to a server
     * this process has talked to before resumes on its own while [resumption] is [QuicResumption.None]. This
     * process's memory by default; [QuicSessionStore.NotKept] opts out. Ignored for the server role.
     */
    val sessionStore: QuicSessionStore = QuicSessionStore.Default,
    /** Which streams the peer may open, and how many of each at once: the stream limits this endpoint advertises. */
    val incomingStreams: IncomingStreams = IncomingStreams.ByRole,
    /** The application error codes the library resets a stream with when it must do so itself. */
    val abortCodes: QuicAbortCodes = QuicAbortCodes(),
) {
    init {
        if (applicationProtocols.isEmpty()) throw InvalidQuicOptionException(InvalidQuicOption.NoApplicationProtocol)
        keepAliveWithin(keepAlive, idleTimeout)
    }
}

/** Throws [InvalidQuicOptionException] when [keepAlive] would ping no sooner than [idleTimeout] ends the connection. */
private fun keepAliveWithin(
    keepAlive: KeepAlivePolicy,
    idleTimeout: IdleTimeout,
) {
    when (keepAlive) {
        is KeepAlivePolicy.Off -> Unit
        is KeepAlivePolicy.Every ->
            when (idleTimeout) {
                is IdleTimeout.Never -> Unit
                is IdleTimeout.After ->
                    if (keepAlive.interval >= idleTimeout.duration) {
                        throw InvalidQuicOptionException(
                            InvalidQuicOption.KeepAliveNotBelowIdleTimeout(keepAlive.interval, idleTimeout.duration),
                        )
                    }
            }
    }
}
