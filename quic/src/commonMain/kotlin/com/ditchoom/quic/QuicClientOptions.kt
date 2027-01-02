@file:OptIn(ExperimentalMultipathApi::class)

package com.ditchoom.quic

import com.ditchoom.buffer.ByteCount
import com.ditchoom.network.StandbyLink
import com.ditchoom.outcome.Value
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
import com.ditchoom.transport.tls.ApplicationProtocol
import com.ditchoom.transport.tls.CertificateCheck
import com.ditchoom.transport.tls.CertificateHash
import com.ditchoom.transport.tls.TlsIdentity

/**
 * What a QUIC client sets: what both roles have ([QuicOptions]), how it checks its server, and how it resumes and moves. [Default], changed by the
 * `with` functions.
 */
@Value
class QuicClientOptions
    private constructor(
        internal val shared: SharedQuicOptions,
        /**
         * How this client checks that it talks to the right server: [CertificateCheck.Required.Default] unless set, the system's roots and
         * the server's name.
         */
        val certificateCheck: CertificateCheck,
        /**
         * The certificates of which the server's own has to be one as well: those a WebTransport session names beside a [certificateCheck] of the
         * app's own. Empty when it names none.
         */
        @InternalQuicApi val sessionHashes: List<CertificateHash>,
        /** Borrowed by a connect only. See [withClientIdentity]. */
        @InternalQuicApi val clientIdentity: QuicClientIdentity,
        /**
         * The session this connection offers — [QuicResumption.None] for none of the
         * app's own (the connection then offers one [sessionStore] kept), or a ticket an earlier connection received,
         * resumed with ([QuicResumption.ResumeWithEarlyData]) or without ([QuicResumption.Resume]) 0-RTT data. The
         * handshake's answer is [QuicHandshakeFacts.resumption].
         *
         * Every attempt of a connect offers it, and a raced connect makes several — so a
         * [QuicResumption.ResumeWithEarlyData] block runs once per attempt. See its documentation.
         */
        val resumption: QuicResumption,
        /**
         * Where the tickets servers issue are kept, so a reconnect to a server
         * this process has talked to before resumes on its own while [resumption] is [QuicResumption.None]. This
         * process's memory by default; [QuicSessionStore.NotKept] opts out.
         */
        val sessionStore: QuicSessionStore,
        /**
         * Under [ClientMigration.WhenPossible], whether a second link is kept attached, or asked for
         * once the path's answers are late, for the connection to move onto. Defaults to [StandbyLink.OnDemand]; [QuicNetwork.Moves.changeStandbyLink] changes it while
         * the connection runs. A connect asking for [StandbyLink.KeepReady] is refused with
         * [QuicRefusal.Platform.StandbyLinkNotHeld] where no standby link can be held (every platform but Android with a socket that
         * can be pinned) and under [ClientMigration.Never].
         */
        val standbyLink: StandbyLink,
        /**
         * Whether this client moves its connection to another network when its own goes (RFC 9000 §9). Defaults to
         * [ClientMigration.WhenPossible], because surviving a network change is the reason to run QUIC over TCP.
         */
        val migration: ClientMigration,
    ) : QuicOptions {
        @InternalQuicApi override val applicationProtocols: List<ApplicationProtocol> get() = shared.applicationProtocols
        override val flowControl: FlowControl get() = shared.flowControl
        override val congestionControl: CongestionControl get() = shared.congestionControl
        override val pacing: Pacing get() = shared.pacing
        override val idleTimeout: IdleTimeout get() = shared.idleTimeout
        override val keepAlive: KeepAlivePolicy get() = shared.keepAlive
        override val closeLinger: QuicCloseLinger get() = shared.closeLinger
        override val maxUdpPayloadSize: ByteCount get() = shared.maxUdpPayloadSize
        override val initialCongestionWindow: InitialCongestionWindow get() = shared.initialCongestionWindow
        override val activeConnectionIdLimit: Long get() = shared.activeConnectionIdLimit
        override val pmtuDiscovery: PmtuDiscovery get() = shared.pmtuDiscovery
        override val grease: Grease get() = shared.grease
        override val datagrams: DatagramSupport get() = shared.datagrams

        @InternalQuicApi override val trace: Tracing get() = shared.trace

        @ExperimentalMultipathApi override val multipath: QuicMultipath get() = shared.multipath
        override val handshakePacing: HandshakePacing get() = shared.handshakePacing
        override val handshakePolicy: HandshakePolicy get() = shared.handshakePolicy
        override val udpBatching: UdpBatching get() = shared.udpBatching
        override val incomingStreams: IncomingStreams get() = shared.incomingStreams
        override val abortCodes: QuicAbortCodes get() = shared.abortCodes

        private fun with(
            shared: SharedQuicOptions = this.shared,
            certificateCheck: CertificateCheck = this.certificateCheck,
            sessionHashes: List<CertificateHash> = this.sessionHashes,
            clientIdentity: QuicClientIdentity = this.clientIdentity,
            resumption: QuicResumption = this.resumption,
            sessionStore: QuicSessionStore = this.sessionStore,
            standbyLink: StandbyLink = this.standbyLink,
            migration: ClientMigration = this.migration,
        ): QuicClientOptions =
            QuicClientOptions(shared, certificateCheck, sessionHashes, clientIdentity, resumption, sessionStore, standbyLink, migration)

        @InternalQuicApi
        override fun withApplicationProtocols(applicationProtocols: List<ApplicationProtocol>): QuicClientOptions =
            with(shared.copy(applicationProtocols = applicationProtocols))

        override fun withFlowControl(flowControl: FlowControl): QuicClientOptions = with(shared.copy(flowControl = flowControl))

        override fun withCongestionControl(congestionControl: CongestionControl): QuicClientOptions =
            with(shared.copy(congestionControl = congestionControl))

        override fun withPacing(pacing: Pacing): QuicClientOptions = with(shared.copy(pacing = pacing))

        override fun withIdleTimeout(idleTimeout: IdleTimeout): QuicClientOptions = with(shared.copy(idleTimeout = idleTimeout))

        override fun withKeepAlive(keepAlive: KeepAlivePolicy): QuicClientOptions = with(shared.copy(keepAlive = keepAlive))

        override fun withCloseLinger(closeLinger: QuicCloseLinger): QuicClientOptions = with(shared.copy(closeLinger = closeLinger))

        override fun withMaxUdpPayloadSize(maxUdpPayloadSize: ByteCount): QuicClientOptions =
            with(shared.copy(maxUdpPayloadSize = maxUdpPayloadSize))

        override fun withInitialCongestionWindow(initialCongestionWindow: InitialCongestionWindow): QuicClientOptions =
            with(shared.copy(initialCongestionWindow = initialCongestionWindow))

        override fun withActiveConnectionIdLimit(activeConnectionIdLimit: Long): QuicClientOptions =
            with(shared.copy(activeConnectionIdLimit = activeConnectionIdLimit))

        override fun withPmtuDiscovery(pmtuDiscovery: PmtuDiscovery): QuicClientOptions = with(shared.copy(pmtuDiscovery = pmtuDiscovery))

        override fun withGrease(grease: Grease): QuicClientOptions = with(shared.copy(grease = grease))

        override fun withDatagrams(datagrams: DatagramSupport): QuicClientOptions = with(shared.copy(datagrams = datagrams))

        @ExperimentalSansIoApi
        override fun withReplay(capture: QuicTraceCapture): QuicClientOptions = with(shared.copy(trace = Tracing.Captured(capture)))

        @ExperimentalMultipathApi
        override fun withMultipath(multipath: QuicMultipath): QuicClientOptions = with(shared.copy(multipath = multipath))

        override fun withHandshakePacing(handshakePacing: HandshakePacing): QuicClientOptions =
            with(shared.copy(handshakePacing = handshakePacing))

        override fun withHandshakePolicy(handshakePolicy: HandshakePolicy): QuicClientOptions =
            with(shared.copy(handshakePolicy = handshakePolicy))

        override fun withUdpBatching(udpBatching: UdpBatching): QuicClientOptions = with(shared.copy(udpBatching = udpBatching))

        override fun withIncomingStreams(incomingStreams: IncomingStreams): QuicClientOptions =
            with(shared.copy(incomingStreams = incomingStreams))

        override fun withAbortCodes(abortCodes: QuicAbortCodes): QuicClientOptions = with(shared.copy(abortCodes = abortCodes))

        /** This value checking the server's certificate as [certificateCheck] says. */
        fun withCertificateCheck(certificateCheck: CertificateCheck): QuicClientOptions = with(certificateCheck = certificateCheck)

        /** This value whose server's own certificate has to be one of [hashes] as well, with W3C's rules for it, whatever [certificateCheck] is. */
        @InternalQuicApi
        fun withSessionHashes(hashes: List<CertificateHash>): QuicClientOptions = with(sessionHashes = hashes.distinct())

        /**
         * Present [identity] if the server requests a certificate. The client must verify the server during TLS, before
         * sending its certificate. Supply explicit roots where the platform checks system trust after the handshake.
         * Pins and app verifiers run too late and are refused with a client identity.
         *
         * Each connect uses a fresh handshake, bypasses [sessionStore] and refuses explicit [resumption].
         * Keep the identity's buffers and password intact until all connects using them have returned or been cancelled.
         * Clear them only then and do not reuse the identity afterwards.
         */
        fun withClientIdentity(identity: TlsIdentity): QuicClientOptions = with(clientIdentity = QuicClientIdentity.Presents(identity))

        /** This value without a client certificate. */
        fun withoutClientIdentity(): QuicClientOptions =
            when (clientIdentity) {
                QuicClientIdentity.None -> this
                is QuicClientIdentity.Presents -> with(clientIdentity = QuicClientIdentity.None)
            }

        /** This value with [resumption]. */
        fun withResumption(resumption: QuicResumption): QuicClientOptions = with(resumption = resumption)

        /** This value with [sessionStore]. */
        fun withSessionStore(sessionStore: QuicSessionStore): QuicClientOptions = with(sessionStore = sessionStore)

        /** This value with [standbyLink]. */
        fun withStandbyLink(standbyLink: StandbyLink): QuicClientOptions = with(standbyLink = standbyLink)

        /** This value with [migration]. */
        fun withMigration(migration: ClientMigration): QuicClientOptions = with(migration = migration)

        override fun toString(): String =
            "QuicClientOptions($shared, certificateCheck=$certificateCheck, sessionHashes=$sessionHashes, clientIdentity=$clientIdentity, resumption=$resumption, sessionStore=$sessionStore, standbyLink=$standbyLink, migration=$migration)"

        companion object {
            /** Every option at its default. */
            val Default: QuicClientOptions =
                QuicClientOptions(
                    shared = SharedQuicOptions.Default,
                    certificateCheck = CertificateCheck.Required.Default,
                    sessionHashes = emptyList(),
                    clientIdentity = QuicClientIdentity.None,
                    resumption = QuicResumption.None,
                    sessionStore = QuicSessionStore.Default,
                    standbyLink = StandbyLink.OnDemand,
                    migration = ClientMigration.WhenPossible,
                )
        }
    }
