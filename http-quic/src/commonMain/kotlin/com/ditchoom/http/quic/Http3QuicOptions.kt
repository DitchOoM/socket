package com.ditchoom.http.quic

import com.ditchoom.buffer.ByteCount
import com.ditchoom.http.ExperimentalHttpApi
import com.ditchoom.network.StandbyLink
import com.ditchoom.outcome.Value
import com.ditchoom.quic.ClientMigration
import com.ditchoom.quic.DatagramSupport
import com.ditchoom.quic.Grease
import com.ditchoom.quic.HandshakePolicy
import com.ditchoom.quic.IdleTimeout
import com.ditchoom.quic.IncomingStreams
import com.ditchoom.quic.KeepAlivePolicy
import com.ditchoom.quic.PmtuDiscovery
import com.ditchoom.quic.QuicAbortCodes
import com.ditchoom.quic.QuicClientOptions
import com.ditchoom.quic.QuicCloseLinger
import com.ditchoom.quic.session.QuicResumption
import com.ditchoom.quic.session.QuicSessionStore
import com.ditchoom.quic.trace.QuicTraceCapture
import com.ditchoom.quic.tuning.CongestionControl
import com.ditchoom.quic.tuning.FlowControl
import com.ditchoom.quic.tuning.HandshakePacing
import com.ditchoom.quic.tuning.InitialCongestionWindow
import com.ditchoom.quic.tuning.Pacing
import com.ditchoom.quic.tuning.UdpBatching
import com.ditchoom.sansio.ExperimentalSansIoApi

/**
 * What [withHttp3] and [withHttp3Only] take of QUIC: the tuning and the resumption of the connections, and nothing that says how a server is checked or
 * which certificate the client shows. There is no `withCertificateCheck` here and no client identity, so an option that would be a second word on it
 * does not compile: [com.ditchoom.http.client.HttpSettings.withTls] says it for every version, and QUIC is given what it says.
 *
 * [Default] is [QuicClientOptions.Default] without either; each `with` answers a new value. What is not here is what the HTTP/3 client sets itself
 * (the application protocols) or cannot offer (multipath): a connection that needs those is made with `connectQuic`, not over HTTP.
 *
 * ```kotlin given="pin: KeyPin"
 * val settings = HttpSettings.Default
 *     .withTls(TlsConfig.Default.withCertificateCheck(CertificateCheck.PinnedKey.of(KeyPins.of(pin))))
 *     .withHttp3(Quiche, Http3QuicOptions.Default.withMigration(ClientMigration.Never))
 * ```
 */
@ExperimentalHttpApi
@Value
public class Http3QuicOptions private constructor(
    internal val quic: QuicClientOptions,
) {
    /** The flow control limits. */
    public val flowControl: FlowControl get() = quic.flowControl

    /** The congestion control. */
    public val congestionControl: CongestionControl get() = quic.congestionControl

    /** The pacing. */
    public val pacing: Pacing get() = quic.pacing

    /** How long a silent connection is kept. */
    public val idleTimeout: IdleTimeout get() = quic.idleTimeout

    /** Whether the connection is kept alive while idle. */
    public val keepAlive: KeepAlivePolicy get() = quic.keepAlive

    /** How long a close lingers for the peer's acknowledgement. */
    public val closeLinger: QuicCloseLinger get() = quic.closeLinger

    /** The largest UDP payload the client sends. */
    public val maxUdpPayloadSize: ByteCount get() = quic.maxUdpPayloadSize

    /** The window a connection starts with. */
    public val initialCongestionWindow: InitialCongestionWindow get() = quic.initialCongestionWindow

    /** How many connection ids the peer may give this side. */
    public val activeConnectionIdLimit: Long get() = quic.activeConnectionIdLimit

    /** Path MTU discovery. */
    public val pmtuDiscovery: PmtuDiscovery get() = quic.pmtuDiscovery

    /** Whether reserved values are sent to keep the peer honest. */
    public val grease: Grease get() = quic.grease

    /** Whether QUIC datagrams are offered. */
    public val datagrams: DatagramSupport get() = quic.datagrams

    /** How the handshake is paced. */
    public val handshakePacing: HandshakePacing get() = quic.handshakePacing

    /** How long the handshake may take. */
    public val handshakePolicy: HandshakePolicy get() = quic.handshakePolicy

    /** How sends are batched onto the UDP socket. */
    public val udpBatching: UdpBatching get() = quic.udpBatching

    /** Which streams the peer may open. */
    public val incomingStreams: IncomingStreams get() = quic.incomingStreams

    /** The application error codes a close uses. */
    public val abortCodes: QuicAbortCodes get() = quic.abortCodes

    /** The session these connections offer: none of the app's own, or a ticket an earlier connection received. */
    public val resumption: QuicResumption get() = quic.resumption

    /** Where the tickets servers issue are kept. */
    public val sessionStore: QuicSessionStore get() = quic.sessionStore

    /** Whether a second link is kept for the connection to move onto. */
    public val standbyLink: StandbyLink get() = quic.standbyLink

    /** Whether a connection moves to another network when its own goes. */
    public val migration: ClientMigration get() = quic.migration

    /** This value with [flowControl]. */
    public fun withFlowControl(flowControl: FlowControl): Http3QuicOptions = Http3QuicOptions(quic.withFlowControl(flowControl))

    /** This value with [congestionControl]. */
    public fun withCongestionControl(congestionControl: CongestionControl): Http3QuicOptions =
        Http3QuicOptions(quic.withCongestionControl(congestionControl))

    /** This value with [pacing]. */
    public fun withPacing(pacing: Pacing): Http3QuicOptions = Http3QuicOptions(quic.withPacing(pacing))

    /** This value with [idleTimeout]. */
    public fun withIdleTimeout(idleTimeout: IdleTimeout): Http3QuicOptions = Http3QuicOptions(quic.withIdleTimeout(idleTimeout))

    /** This value with [keepAlive]. */
    public fun withKeepAlive(keepAlive: KeepAlivePolicy): Http3QuicOptions = Http3QuicOptions(quic.withKeepAlive(keepAlive))

    /** This value with [closeLinger]. */
    public fun withCloseLinger(closeLinger: QuicCloseLinger): Http3QuicOptions = Http3QuicOptions(quic.withCloseLinger(closeLinger))

    /** This value with [maxUdpPayloadSize]. */
    public fun withMaxUdpPayloadSize(maxUdpPayloadSize: ByteCount): Http3QuicOptions =
        Http3QuicOptions(quic.withMaxUdpPayloadSize(maxUdpPayloadSize))

    /** This value with [initialCongestionWindow]. */
    public fun withInitialCongestionWindow(initialCongestionWindow: InitialCongestionWindow): Http3QuicOptions =
        Http3QuicOptions(quic.withInitialCongestionWindow(initialCongestionWindow))

    /** This value with [activeConnectionIdLimit]. */
    public fun withActiveConnectionIdLimit(activeConnectionIdLimit: Long): Http3QuicOptions =
        Http3QuicOptions(quic.withActiveConnectionIdLimit(activeConnectionIdLimit))

    /** This value with [pmtuDiscovery]. */
    public fun withPmtuDiscovery(pmtuDiscovery: PmtuDiscovery): Http3QuicOptions = Http3QuicOptions(quic.withPmtuDiscovery(pmtuDiscovery))

    /** This value with [grease]. */
    public fun withGrease(grease: Grease): Http3QuicOptions = Http3QuicOptions(quic.withGrease(grease))

    /** This value with [datagrams]. */
    public fun withDatagrams(datagrams: DatagramSupport): Http3QuicOptions = Http3QuicOptions(quic.withDatagrams(datagrams))

    /** This value with [handshakePacing]. */
    public fun withHandshakePacing(handshakePacing: HandshakePacing): Http3QuicOptions =
        Http3QuicOptions(quic.withHandshakePacing(handshakePacing))

    /** This value with [handshakePolicy]. */
    public fun withHandshakePolicy(handshakePolicy: HandshakePolicy): Http3QuicOptions =
        Http3QuicOptions(quic.withHandshakePolicy(handshakePolicy))

    /** This value with [udpBatching]. */
    public fun withUdpBatching(udpBatching: UdpBatching): Http3QuicOptions = Http3QuicOptions(quic.withUdpBatching(udpBatching))

    /** This value with [incomingStreams]. */
    public fun withIncomingStreams(incomingStreams: IncomingStreams): Http3QuicOptions =
        Http3QuicOptions(quic.withIncomingStreams(incomingStreams))

    /** This value with [abortCodes]. */
    public fun withAbortCodes(abortCodes: QuicAbortCodes): Http3QuicOptions = Http3QuicOptions(quic.withAbortCodes(abortCodes))

    /** This value recording its connections into [capture]. */
    @ExperimentalSansIoApi
    public fun withReplay(capture: QuicTraceCapture): Http3QuicOptions = Http3QuicOptions(quic.withReplay(capture))

    /** This value with [resumption]. */
    public fun withResumption(resumption: QuicResumption): Http3QuicOptions = Http3QuicOptions(quic.withResumption(resumption))

    /** This value with [sessionStore]. */
    public fun withSessionStore(sessionStore: QuicSessionStore): Http3QuicOptions = Http3QuicOptions(quic.withSessionStore(sessionStore))

    /** This value with [standbyLink]. */
    public fun withStandbyLink(standbyLink: StandbyLink): Http3QuicOptions = Http3QuicOptions(quic.withStandbyLink(standbyLink))

    /** This value with [migration]. */
    public fun withMigration(migration: ClientMigration): Http3QuicOptions = Http3QuicOptions(quic.withMigration(migration))

    override fun toString(): String = "Http3QuicOptions($quic)"

    public companion object {
        /** Every option at [QuicClientOptions.Default]'s value. */
        public val Default: Http3QuicOptions = Http3QuicOptions(QuicClientOptions.Default)
    }
}
