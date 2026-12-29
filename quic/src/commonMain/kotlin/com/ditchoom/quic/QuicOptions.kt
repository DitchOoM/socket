package com.ditchoom.quic

import com.ditchoom.buffer.ByteCount
import com.ditchoom.buffer.bytes
import com.ditchoom.network.StandbyLink
import com.ditchoom.outcome.Value
import com.ditchoom.quic.session.QuicResumption
import com.ditchoom.quic.session.QuicSessionStore
import com.ditchoom.quic.trace.QuicTraceCapture
import com.ditchoom.quic.trust.AppleTrustSource
import com.ditchoom.quic.trust.ServerCertVerifier
import com.ditchoom.quic.trust.managedCopy
import com.ditchoom.quic.trust.pemCertificates
import com.ditchoom.quic.tuning.CongestionControl
import com.ditchoom.quic.tuning.FlowControl
import com.ditchoom.quic.tuning.HandshakePacing
import com.ditchoom.quic.tuning.InitialCongestionWindow
import com.ditchoom.quic.tuning.Pacing
import com.ditchoom.quic.tuning.UdpBatching
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.transport.tls.ApplicationProtocol
import com.ditchoom.transport.tls.CertificateCheck
import com.ditchoom.transport.tls.CertificateHash
import com.ditchoom.transport.tls.ClientTrust
import com.ditchoom.transport.tls.TlsIdentity
import kotlin.jvm.JvmInline
import kotlin.time.Duration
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
     * On the core engine it waits at most ten seconds, and a write after the close is refused at
     * once; on the legacy driver, at most the connection's
     * [QuicOptions.idleTimeout].
     *
     * It returns as soon as delivery is done: the limit is a cap for a peer that stops acknowledging,
     * not a delay.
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

/** How long a connection may go without receiving anything before it ends (RFC 9000 §10.1, `max_idle_timeout`). */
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
     * ([MigrationPolicy.Automatic]), lives until the application closes it. It does not poll meanwhile: its tries for a new path grow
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

/** Whether a connection's QUIC traffic is recorded for deterministic replay. */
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
 * What only QUIC has to set: [Default], changed by the `with` functions, each answering a new value. The application
 * protocols are not here: a connect or a bind takes its [Alpn]. What every transport has is in
 * [com.ditchoom.transport.TransportConfig] alone: the memory, how long a stream's read and write wait, the time a connect has, the network
 * monitor.
 */
@OptIn(ExperimentalMultipathApi::class)
class QuicOptions
    private constructor(
        /** The protocols this endpoint offers, set by the connect or bind from its [Alpn]. */
        @InternalQuicApi val applicationProtocols: List<ApplicationProtocol>,
        /** Flow control limits. */
        val flowControl: FlowControl,
        /**
         * Congestion control algorithm and per-algorithm options. [CongestionControl.Bbr2] by default: it holds
         * its rate through the occasional loss of a delayed path, where CUBIC can stay at a few megabytes of
         * window for seconds. [CongestionControl.Cubic] costs fewer retransmits on a shallow bottleneck queue.
         */
        val congestionControl: CongestionControl,
        /** Send pacing configuration. */
        val pacing: Pacing,
        /** How long the connection may go without receiving before it ends. */
        val idleTimeout: IdleTimeout,
        /**
         * Whether an idle connection pings to stay alive. [KeepAlivePolicy.Off] by default. The two settings are independent
         * values, so the order of `withKeepAlive` and `withIdleTimeout` never matters; a connect or a serve whose
         * [KeepAlivePolicy.Every] interval is not shorter than its [IdleTimeout.After] duration is refused with
         * [QuicRefusal.Option.KeepAlive.NotBelowIdleTimeout].
         */
        val keepAlive: KeepAlivePolicy,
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
        val closeLinger: QuicCloseLinger,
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
        val maxUdpPayloadSize: ByteCount,
        /** The congestion window a connection starts with. */
        val initialCongestionWindow: InitialCongestionWindow,
        /**
         * Whether — and by whom — this connection's local path may move (RFC 9000 §9). Defaults to
         * [MigrationPolicy.Automatic], because surviving a network change is the reason to run QUIC over TCP.
         *
         * One decision replacing the `disableActiveMigration` + `autoMigrateOnNetworkChange` pair, whose
         * fourth combination (advertise `disable_active_migration` *and* react to network changes) was a
         * contradiction the constructor resolved silently. See [MigrationPolicy].
         */
        val migration: MigrationPolicy,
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
        val activeConnectionIdLimit: Long,
        /**
         * How a client checks its server's certificate: [CertificateCheck.Required] by default. The certificate's name is always
         * checked with the chain, so [com.ditchoom.transport.tls.HostnameCheck.Skipped] is refused
         * ([QuicRefusal.Option.Trust.NameAlwaysChecked]). With [CertificateCheck.Skipped] a [pinned hash][serverCertificateHashes],
         * a [verifier][serverCertVerifiers] and [trust] in named anchors still check. On a server it changes nothing: whether a server
         * asks its clients for a certificate is [QuicTlsConfig.clientAuth].
         */
        val certificateCheck: CertificateCheck,
        /**
         * The roots a client's server has to lead to: [ClientTrust.System] by default.
         *
         * [ClientTrust.Anchors] is for a server whose chain roots in a private authority, without installing that authority in a system's
         * store. Each anchor must be a CA certificate (`basicConstraints` `CA:TRUE`). They are all that is trusted: no file, folder or store of
         * the system counts beside them. They turn the check on, whatever [certificateCheck] says. PEM without a certificate in it is
         * refused ([QuicRefusal.Option.Trust.NoCertificate]), and so are anchors beside a pinned hash that alone decides
         * ([QuicRefusal.Option.Trust.AnchorsNotUsed]). The PEM is copied by [withTrust], so its buffer may be freed then.
         *
         * [ClientTrust.System] is the JVM trust store (`cacerts`), the system CA bundle on Linux (with what the environment's
         * `SSL_CERT_FILE` and `SSL_CERT_DIR` name; where the JVM or Linux has no certificate at all a connect is refused:
         * [QuicRefusal.Platform.NoSystemRoots]), with Kotlin/Native on macOS and iOS the system's own trust through Security.framework
         * (keychain, MDM and user roots, OS revocation) or the bundled Mozilla roots if [appleTrustSource] asks for them, and on Android
         * the platform's trust manager with the app's network security configuration.
         *
         * A server's options name none: the authorities a server's clients have to lead to are [QuicTlsConfig.clientAuth], and a serve whose
         * options name anchors is refused ([QuicRefusal.Option.Trust.SetOnAServer]).
         */
        val trust: ClientTrust,
        /** Borrowed by a connect only. See [withClientIdentity]. */
        @InternalQuicApi val clientIdentity: QuicClientIdentity,
        /** The certificates of [trust], a PEM block each: what the engine loads. */
        @InternalQuicApi val trustedCaCertificatesPem: List<String>,
        /**
         * Pinned server **leaf**-certificate hashes (W3C WebTransport `serverCertificateHashes`). When
         * non-empty, the peer's TLS leaf certificate is accepted iff the hash of its DER encoding matches one
         * of these. Empty (the default) disables leaf-hash pinning. See [certificateHashVerification] for how
         * this combines with chain validation.
         *
         * Unlike [ClientTrust.Anchors] (CA-anchor pinning), this pins the leaf itself, so it can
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
         * every connect is refused ([QuicRefusal.Platform.NoQuic]) before a certificate exists.
         *
         * **Every platform with a QUIC engine parses the pinned leaf's fields and enforces the
         * constraints**, so a pinned leaf whose hash matches can still be rejected with a
         * [com.ditchoom.transport.CertificateHashPinningException]:
         * `NotTemporallyValid` (expired or not yet valid), `ValidityPeriodTooLong` (validity > 14 days),
         * `UnsupportedPublicKey` (not ECDSA P-256 — including an EC key carrying explicit domain parameters
         * instead of a namedCurve OID, which the walk reads successfully and reports as *not* the named
         * P-256), or `CertificateParseFailed` for a leaf whose DER the shared walk cannot read at all — it
         * accepts the ordinary shapes but not, for example, a UTCTime without seconds or a GeneralizedTime
         * with fractional seconds or a numeric UTC offset. Confirm the pinned leaf is EC P-256, currently
         * valid, and issued for 14 days or less. Callers who pin no hashes are unaffected.
         */
        val serverCertificateHashes: List<CertificateHash>,
        /**
         * How [serverCertificateHashes] combines with ordinary chain validation. Ignored when
         * [serverCertificateHashes] is empty. Defaults to [CertificateHashVerification.HashOnly] (browser
         * parity — the leaf hash is the sole trust check); set [CertificateHashVerification.RequireBoth] to
         * additionally require the chain to validate (native-only, defense in depth for CA-issued leaves).
         */
        val certificateHashVerification: CertificateHashVerification,
        /** Whether the path MTU is probed above [maxUdpPayloadSize]: [PmtuDiscovery.Off] by default. */
        val pmtuDiscovery: PmtuDiscovery,
        /**
         * **Server-side**: [ServerEarlyData.Accepted] accepts 0-RTT from resuming clients, and issue session tickets that permit it
         * (RFC 9001 §4.6.1). 0-RTT data can be replayed (RFC 8446 §8, RFC 9001 §9.2): a stream the client
         * opens early arrives as [com.ditchoom.io.Arrival.Early], a handle with no read verbs until the
         * app waits for the handshake ([com.ditchoom.io.Arrival.Early.confirmed]) or vouches for a replay
         * ([com.ditchoom.io.Arrival.Early.acceptReplay]). A datagram the client sends
         * as 0-RTT reaches no receive until the handshake completed, and none of a handshake that never does.
         * The handler itself starts once 0-RTT is accepted, so work it does before reading can run for a
         * replayed handshake too. It starts with the client's certificate the resumed session carries, the
         * one [QuicTlsConfig.clientAuth] had checked when the session's ticket was issued.
         *
         * Ignored for the client role, which asks for 0-RTT per connection through [resumption].
         */
        val earlyData: ServerEarlyData,
        /** Whether GREASE values are sent (RFC 8701, RFC 9287): [Grease.Sent] by default. */
        val grease: Grease,
        /** Whether the connection carries unreliable datagrams (RFC 9221). [DatagramSupport.Disabled] by default. */
        val datagrams: DatagramSupport,
        /**
         * Deterministic-replay trace capture (RFC_DETERMINISTIC_SIMULATION.md §5). [Tracing.Off] by default. With
         * [Tracing.Captured] each connection's QUIC traffic — and, with [QuicTraceCapture.networkObservations], the
         * stream of the config's network monitor — is recorded onto the sink its capture mints, for replay through the
         * sim harness.
         */
        val trace: Tracing,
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
        val resumption: QuicResumption,
        /**
         * **Client-side, under [MigrationPolicy.Automatic]**: whether a second link is kept attached, or asked for
         * once the path's answers are late, for the connection to move onto. Defaults to [StandbyLink.OnDemand]; [QuicConnection.changeStandbyLink] changes it while
         * the connection runs. A connect asking for [StandbyLink.KeepReady] is refused with
         * [QuicRefusal.Platform.StandbyLinkNotHeld] where no standby link can be held (every platform but Android with a socket that
         * can be pinned) and under every [MigrationPolicy] but [MigrationPolicy.Automatic]. Ignored for the server role.
         */
        val standbyLink: StandbyLink,
        /** Whether the connection offers its peer several paths at once (RFC 10069): [QuicMultipath.Off] by default. */
        @ExperimentalMultipathApi val multipath: QuicMultipath,
        /**
         * **Client-side**: verifiers consulted in order with the server's whole certificate chain after the
         * handshake and before the connection is handed to the caller; the first rejection fails the connect.
         * See [ServerCertVerifier]. Ignored for the server role.
         */
        val serverCertVerifiers: List<ServerCertVerifier>,
        /**
         * **Client-side, Kotlin/Native on macOS/iOS/tvOS/watchOS**: what [ClientTrust.System] is. Defaults to the system's own trust
         * ([AppleTrustSource.SystemTrustStore], via Security.framework). [AppleTrustSource.BundledMozillaRoots] is refused on every other
         * platform and beside [ClientTrust.Anchors] ([QuicRefusal.Option.Trust.BundledRootsNotUsed]).
         */
        val appleTrustSource: AppleTrustSource,
        /** How the run-to-completion core retransmits the handshake before it is confirmed. */
        val handshakePacing: HandshakePacing,
        /**
         * How long one connection's handshake may take before that connection ends, on a client and on a server.
         * [com.ditchoom.transport.TransportConfig.connectTimeout] is the other limit, a client's only: the whole connect, from the name's
         * lookup through every address tried until one of them completed its handshake. A connect ends at the first of the two that passes.
         */
        val handshakePolicy: HandshakePolicy,
        /** How many datagrams one system call of the run-to-completion core's sockets may carry. */
        val udpBatching: UdpBatching,
        /**
         * **Client-side, run-to-completion core**: where the tickets servers issue are kept, so a reconnect to a server
         * this process has talked to before resumes on its own while [resumption] is [QuicResumption.None]. This
         * process's memory by default; [QuicSessionStore.NotKept] opts out. Ignored for the server role.
         */
        val sessionStore: QuicSessionStore,
        /** Which streams the peer may open, and how many of each at once: the stream limits this endpoint advertises. */
        val incomingStreams: IncomingStreams,
        /** The application error codes the library resets a stream with when it must do so itself. */
        val abortCodes: QuicAbortCodes,
        /**
         * **Server-side**: how many connections wait at once for the application to accept them, [AcceptQueueLength.Default] unless
         * set. While that many wait, a new client is refused with CONNECTION_REFUSED at its first packet and the server keeps nothing
         * of it. A connection that ends while it waits stays in the queue when it received something nobody read, and is accepted with that
         * and its end; one that holds nothing leaves the queue.
         *
         * New clients are refused the same way while 16 MiB arrived for the connections that wait, the open and the ended ones together. No open
         * connection is cut for that: each may go on sending until its window is full, so the most that waits is this number times [flowControl]'s
         * [FlowControl.initialMaxData] (10 MiB unless set), and a server that accepts slowly sets one of the two smaller. A connection that ends
         * while the ended ones alone hold 16 MiB is let go with what it received, and the observer is told ([EndedConnectionLetGo]).
         * Ignored for the client role.
         */
        val acceptQueue: AcceptQueueLength,
    ) {
        private fun copy(
            applicationProtocols: List<ApplicationProtocol> = this.applicationProtocols,
            flowControl: FlowControl = this.flowControl,
            congestionControl: CongestionControl = this.congestionControl,
            pacing: Pacing = this.pacing,
            idleTimeout: IdleTimeout = this.idleTimeout,
            keepAlive: KeepAlivePolicy = this.keepAlive,
            closeLinger: QuicCloseLinger = this.closeLinger,
            maxUdpPayloadSize: ByteCount = this.maxUdpPayloadSize,
            initialCongestionWindow: InitialCongestionWindow = this.initialCongestionWindow,
            migration: MigrationPolicy = this.migration,
            activeConnectionIdLimit: Long = this.activeConnectionIdLimit,
            certificateCheck: CertificateCheck = this.certificateCheck,
            trust: ClientTrust = this.trust,
            clientIdentity: QuicClientIdentity = this.clientIdentity,
            trustedCaCertificatesPem: List<String> = this.trustedCaCertificatesPem,
            serverCertificateHashes: List<CertificateHash> = this.serverCertificateHashes,
            certificateHashVerification: CertificateHashVerification = this.certificateHashVerification,
            pmtuDiscovery: PmtuDiscovery = this.pmtuDiscovery,
            earlyData: ServerEarlyData = this.earlyData,
            grease: Grease = this.grease,
            datagrams: DatagramSupport = this.datagrams,
            trace: Tracing = this.trace,
            resumption: QuicResumption = this.resumption,
            standbyLink: StandbyLink = this.standbyLink,
            multipath: QuicMultipath = this.multipath,
            serverCertVerifiers: List<ServerCertVerifier> = this.serverCertVerifiers,
            appleTrustSource: AppleTrustSource = this.appleTrustSource,
            handshakePacing: HandshakePacing = this.handshakePacing,
            handshakePolicy: HandshakePolicy = this.handshakePolicy,
            udpBatching: UdpBatching = this.udpBatching,
            sessionStore: QuicSessionStore = this.sessionStore,
            incomingStreams: IncomingStreams = this.incomingStreams,
            abortCodes: QuicAbortCodes = this.abortCodes,
            acceptQueue: AcceptQueueLength = this.acceptQueue,
        ): QuicOptions =
            QuicOptions(
                applicationProtocols = applicationProtocols,
                flowControl = flowControl,
                congestionControl = congestionControl,
                pacing = pacing,
                idleTimeout = idleTimeout,
                keepAlive = keepAlive,
                closeLinger = closeLinger,
                maxUdpPayloadSize = maxUdpPayloadSize,
                initialCongestionWindow = initialCongestionWindow,
                migration = migration,
                activeConnectionIdLimit = activeConnectionIdLimit,
                certificateCheck = certificateCheck,
                trust = trust,
                clientIdentity = clientIdentity,
                trustedCaCertificatesPem = trustedCaCertificatesPem,
                serverCertificateHashes = serverCertificateHashes,
                certificateHashVerification = certificateHashVerification,
                pmtuDiscovery = pmtuDiscovery,
                earlyData = earlyData,
                grease = grease,
                datagrams = datagrams,
                trace = trace,
                resumption = resumption,
                standbyLink = standbyLink,
                multipath = multipath,
                serverCertVerifiers = serverCertVerifiers,
                appleTrustSource = appleTrustSource,
                handshakePacing = handshakePacing,
                handshakePolicy = handshakePolicy,
                udpBatching = udpBatching,
                sessionStore = sessionStore,
                incomingStreams = incomingStreams,
                abortCodes = abortCodes,
                acceptQueue = acceptQueue,
            )

        /** These options offering [applicationProtocols]: set by the connect or bind from its [Alpn], not by a caller. */
        @InternalQuicApi
        fun withApplicationProtocols(applicationProtocols: List<ApplicationProtocol>): QuicOptions =
            copy(applicationProtocols = applicationProtocols)

        /** This value with [flowControl]. */
        fun withFlowControl(flowControl: FlowControl): QuicOptions = copy(flowControl = flowControl)

        /** This value with [congestionControl]. */
        fun withCongestionControl(congestionControl: CongestionControl): QuicOptions = copy(congestionControl = congestionControl)

        /** This value with [pacing]. */
        fun withPacing(pacing: Pacing): QuicOptions = copy(pacing = pacing)

        /** This value with [idleTimeout]. */
        fun withIdleTimeout(idleTimeout: IdleTimeout): QuicOptions = copy(idleTimeout = idleTimeout)

        /** This value with [keepAlive]. */
        fun withKeepAlive(keepAlive: KeepAlivePolicy): QuicOptions = copy(keepAlive = keepAlive)

        /** This value with [closeLinger]. */
        fun withCloseLinger(closeLinger: QuicCloseLinger): QuicOptions = copy(closeLinger = closeLinger)

        /** This value with [maxUdpPayloadSize]. */
        fun withMaxUdpPayloadSize(maxUdpPayloadSize: ByteCount): QuicOptions = copy(maxUdpPayloadSize = maxUdpPayloadSize)

        /** This value with [initialCongestionWindow]. */
        fun withInitialCongestionWindow(initialCongestionWindow: InitialCongestionWindow): QuicOptions =
            copy(initialCongestionWindow = initialCongestionWindow)

        /** This value with [migration]. */
        fun withMigration(migration: MigrationPolicy): QuicOptions = copy(migration = migration)

        /** This value with [activeConnectionIdLimit]. */
        fun withActiveConnectionIdLimit(activeConnectionIdLimit: Long): QuicOptions =
            copy(activeConnectionIdLimit = activeConnectionIdLimit)

        /** This value checking the server's certificate as [certificateCheck] says. */
        fun withCertificateCheck(certificateCheck: CertificateCheck): QuicOptions = copy(certificateCheck = certificateCheck)

        /**
         * Present [identity] if the server requests a certificate. Only for clients.
         * The server must be verified during TLS, before the client sends its certificate. Use [withTrust] with
         * explicit anchors on platforms that check system trust after TLS. Post-handshake pins and verifiers
         * cannot protect the client's identity and are refused in combination with it.
         *
         * Each such connect performs a fresh handshake, bypasses [sessionStore] and refuses explicit [resumption].
         * Keep the identity's buffers and password intact through all connects using these options. They can be
         * wiped when the last connect returns, fails or is cancelled. Do not reuse the options after wiping.
         */
        fun withClientIdentity(identity: TlsIdentity): QuicOptions = copy(clientIdentity = QuicClientIdentity.Presents(identity))

        /** This value without a client certificate. */
        fun withoutClientIdentity(): QuicOptions = copy(clientIdentity = QuicClientIdentity.None)

        /** This value trusting the roots of [trust], whose PEM is copied here. */
        fun withTrust(trust: ClientTrust): QuicOptions =
            when (trust) {
                ClientTrust.System -> copy(trust = trust, trustedCaCertificatesPem = emptyList())
                is ClientTrust.Anchors ->
                    copy(trust = ClientTrust.Anchors(trust.pem.managedCopy()), trustedCaCertificatesPem = pemCertificates(trust.pem))
            }

        /** This value with a snapshot of [serverCertificateHashes]. A later change of the list cannot change a connect's trust. */
        fun withServerCertificateHashes(serverCertificateHashes: List<CertificateHash>): QuicOptions =
            copy(serverCertificateHashes = buildList { addAll(serverCertificateHashes) })

        /** This value with [certificateHashVerification]. */
        fun withCertificateHashVerification(certificateHashVerification: CertificateHashVerification): QuicOptions =
            copy(certificateHashVerification = certificateHashVerification)

        /** This value with [pmtuDiscovery]. */
        fun withPmtuDiscovery(pmtuDiscovery: PmtuDiscovery): QuicOptions = copy(pmtuDiscovery = pmtuDiscovery)

        /** This value with [earlyData]. */
        fun withEarlyData(earlyData: ServerEarlyData): QuicOptions = copy(earlyData = earlyData)

        /** This value with [acceptQueue]. */
        fun withAcceptQueue(acceptQueue: AcceptQueueLength): QuicOptions = copy(acceptQueue = acceptQueue)

        /** This value with [grease]. */
        fun withGrease(grease: Grease): QuicOptions = copy(grease = grease)

        /** This value with [datagrams]. */
        fun withDatagrams(datagrams: DatagramSupport): QuicOptions = copy(datagrams = datagrams)

        /** This value with [trace]. Until 5.x freezes how a connection is recorded, this may change in any release. */
        @ExperimentalSansIoApi
        fun withTrace(trace: Tracing): QuicOptions = copy(trace = trace)

        /** This value with [resumption]. */
        fun withResumption(resumption: QuicResumption): QuicOptions = copy(resumption = resumption)

        /** This value with [standbyLink]. */
        fun withStandbyLink(standbyLink: StandbyLink): QuicOptions = copy(standbyLink = standbyLink)

        /** This value with [multipath]. */
        @ExperimentalMultipathApi
        fun withMultipath(multipath: QuicMultipath): QuicOptions = copy(multipath = multipath)

        /** This value with a snapshot of [serverCertVerifiers], in the order given. */
        fun withServerCertVerifiers(serverCertVerifiers: List<ServerCertVerifier>): QuicOptions =
            copy(serverCertVerifiers = buildList { addAll(serverCertVerifiers) })

        /** This value with [appleTrustSource]. */
        fun withAppleTrustSource(appleTrustSource: AppleTrustSource): QuicOptions = copy(appleTrustSource = appleTrustSource)

        /** This value with [handshakePacing]. */
        fun withHandshakePacing(handshakePacing: HandshakePacing): QuicOptions = copy(handshakePacing = handshakePacing)

        /** This value with [handshakePolicy]. */
        fun withHandshakePolicy(handshakePolicy: HandshakePolicy): QuicOptions = copy(handshakePolicy = handshakePolicy)

        /** This value with [udpBatching]. */
        fun withUdpBatching(udpBatching: UdpBatching): QuicOptions = copy(udpBatching = udpBatching)

        /** This value with [sessionStore]. */
        fun withSessionStore(sessionStore: QuicSessionStore): QuicOptions = copy(sessionStore = sessionStore)

        /** This value with [incomingStreams]. */
        fun withIncomingStreams(incomingStreams: IncomingStreams): QuicOptions = copy(incomingStreams = incomingStreams)

        /** This value with [abortCodes]. */
        fun withAbortCodes(abortCodes: QuicAbortCodes): QuicOptions = copy(abortCodes = abortCodes)

        override fun equals(other: Any?): Boolean =
            other is QuicOptions &&
                applicationProtocols == other.applicationProtocols &&
                flowControl == other.flowControl &&
                congestionControl == other.congestionControl &&
                pacing == other.pacing &&
                idleTimeout == other.idleTimeout &&
                keepAlive == other.keepAlive &&
                closeLinger == other.closeLinger &&
                maxUdpPayloadSize == other.maxUdpPayloadSize &&
                initialCongestionWindow == other.initialCongestionWindow &&
                migration == other.migration &&
                activeConnectionIdLimit == other.activeConnectionIdLimit &&
                certificateCheck == other.certificateCheck &&
                trust == other.trust &&
                clientIdentity == other.clientIdentity &&
                serverCertificateHashes == other.serverCertificateHashes &&
                certificateHashVerification == other.certificateHashVerification &&
                pmtuDiscovery == other.pmtuDiscovery &&
                earlyData == other.earlyData &&
                grease == other.grease &&
                datagrams == other.datagrams &&
                trace == other.trace &&
                resumption == other.resumption &&
                standbyLink == other.standbyLink &&
                multipath == other.multipath &&
                serverCertVerifiers == other.serverCertVerifiers &&
                appleTrustSource == other.appleTrustSource &&
                handshakePacing == other.handshakePacing &&
                handshakePolicy == other.handshakePolicy &&
                udpBatching == other.udpBatching &&
                sessionStore == other.sessionStore &&
                incomingStreams == other.incomingStreams &&
                abortCodes == other.abortCodes &&
                acceptQueue == other.acceptQueue

        override fun hashCode(): Int {
            var h = 0
            h = 31 * h + applicationProtocols.hashCode()
            h = 31 * h + flowControl.hashCode()
            h = 31 * h + congestionControl.hashCode()
            h = 31 * h + pacing.hashCode()
            h = 31 * h + idleTimeout.hashCode()
            h = 31 * h + keepAlive.hashCode()
            h = 31 * h + closeLinger.hashCode()
            h = 31 * h + maxUdpPayloadSize.hashCode()
            h = 31 * h + initialCongestionWindow.hashCode()
            h = 31 * h + migration.hashCode()
            h = 31 * h + activeConnectionIdLimit.hashCode()
            h = 31 * h + certificateCheck.hashCode()
            h = 31 * h + trust.hashCode()
            // Never read a private key, even indirectly via the identity's hashCode.
            if (clientIdentity is QuicClientIdentity.Presents) h = 31 * h + 1
            h = 31 * h + serverCertificateHashes.hashCode()
            h = 31 * h + certificateHashVerification.hashCode()
            h = 31 * h + pmtuDiscovery.hashCode()
            h = 31 * h + earlyData.hashCode()
            h = 31 * h + grease.hashCode()
            h = 31 * h + datagrams.hashCode()
            h = 31 * h + trace.hashCode()
            h = 31 * h + resumption.hashCode()
            h = 31 * h + standbyLink.hashCode()
            h = 31 * h + multipath.hashCode()
            h = 31 * h + serverCertVerifiers.hashCode()
            h = 31 * h + appleTrustSource.hashCode()
            h = 31 * h + handshakePacing.hashCode()
            h = 31 * h + handshakePolicy.hashCode()
            h = 31 * h + udpBatching.hashCode()
            h = 31 * h + sessionStore.hashCode()
            h = 31 * h + incomingStreams.hashCode()
            h = 31 * h + abortCodes.hashCode()
            h = 31 * h + acceptQueue.hashCode()
            return h
        }

        override fun toString(): String =
            "QuicOptions(" +
                "applicationProtocols=$applicationProtocols, " +
                "flowControl=$flowControl, " +
                "congestionControl=$congestionControl, " +
                "pacing=$pacing, " +
                "idleTimeout=$idleTimeout, " +
                "keepAlive=$keepAlive, " +
                "closeLinger=$closeLinger, " +
                "maxUdpPayloadSize=$maxUdpPayloadSize, " +
                "initialCongestionWindow=$initialCongestionWindow, " +
                "migration=$migration, " +
                "activeConnectionIdLimit=$activeConnectionIdLimit, " +
                "certificateCheck=$certificateCheck, " +
                "trust=$trust, " +
                "clientIdentity=$clientIdentity, " +
                "serverCertificateHashes=$serverCertificateHashes, " +
                "certificateHashVerification=$certificateHashVerification, " +
                "pmtuDiscovery=$pmtuDiscovery, " +
                "earlyData=$earlyData, " +
                "grease=$grease, " +
                "datagrams=$datagrams, " +
                "trace=$trace, " +
                "resumption=$resumption, " +
                "standbyLink=$standbyLink, " +
                "multipath=$multipath, " +
                "serverCertVerifiers=$serverCertVerifiers, " +
                "appleTrustSource=$appleTrustSource, " +
                "handshakePacing=$handshakePacing, " +
                "handshakePolicy=$handshakePolicy, " +
                "udpBatching=$udpBatching, " +
                "sessionStore=$sessionStore, " +
                "incomingStreams=$incomingStreams, " +
                "abortCodes=$abortCodes, " +
                "acceptQueue=$acceptQueue)"

        companion object {
            /** Every option at its default. */
            val Default: QuicOptions =
                QuicOptions(
                    applicationProtocols = emptyList(),
                    flowControl = FlowControl.Default,
                    congestionControl = CongestionControl.Bbr2,
                    pacing = Pacing.Unlimited,
                    idleTimeout = IdleTimeout.After.fixed(30.seconds),
                    keepAlive = KeepAlivePolicy.Off,
                    closeLinger = QuicCloseLinger.Default,
                    maxUdpPayloadSize = 1452.bytes,
                    initialCongestionWindow = InitialCongestionWindow.EngineDefault,
                    migration = MigrationPolicy.Automatic,
                    activeConnectionIdLimit = 8,
                    certificateCheck = CertificateCheck.Required(),
                    trust = ClientTrust.System,
                    clientIdentity = QuicClientIdentity.None,
                    trustedCaCertificatesPem = emptyList(),
                    serverCertificateHashes = emptyList(),
                    certificateHashVerification = CertificateHashVerification.HashOnly,
                    pmtuDiscovery = PmtuDiscovery.Off,
                    earlyData = ServerEarlyData.Refused,
                    grease = Grease.Sent,
                    datagrams = DatagramSupport.Disabled,
                    trace = Tracing.Off,
                    resumption = QuicResumption.None,
                    standbyLink = StandbyLink.OnDemand,
                    multipath = QuicMultipath.Off,
                    serverCertVerifiers = emptyList(),
                    appleTrustSource = AppleTrustSource.SystemTrustStore,
                    handshakePacing = HandshakePacing.Adaptive(),
                    handshakePolicy = HandshakePolicy.Bounded(10.seconds),
                    udpBatching = UdpBatching.Newest,
                    sessionStore = QuicSessionStore.Default,
                    incomingStreams = IncomingStreams.ByRole,
                    abortCodes = QuicAbortCodes.Default,
                    acceptQueue = AcceptQueueLength.Default,
                )
        }
    }
