@file:OptIn(ExperimentalMultipathApi::class)

package com.ditchoom.quic

import com.ditchoom.buffer.ByteCount
import com.ditchoom.outcome.Value
import com.ditchoom.quic.tuning.CongestionControl
import com.ditchoom.quic.tuning.FlowControl
import com.ditchoom.quic.tuning.HandshakePacing
import com.ditchoom.quic.tuning.InitialCongestionWindow
import com.ditchoom.quic.tuning.Pacing
import com.ditchoom.quic.tuning.UdpBatching
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.transport.tls.ApplicationProtocol

/**
 * What a QUIC server sets: what both roles have ([QuicOptions]), and what it allows its clients. [Default], changed by the `with` functions. Its
 * certificate, and whether it asks its clients for one, are in its [QuicTlsConfig].
 */
@Value
class QuicServerOptions
    private constructor(
        internal val shared: SharedQuicOptions,
        /**
         * Whether a client may move its path to this server (RFC 9000 §9): [MigrationPolicy.Manual], the default, lets it;
         * [MigrationPolicy.Forbidden] tells it not to. A server never moves its own.
         */
        override val migration: ServerMigration,
        /**
         * [ServerEarlyData.Accepted] accepts 0-RTT from resuming clients, and issues session tickets that permit it
         * (RFC 9001 §4.6.1). 0-RTT data can be replayed (RFC 8446 §8, RFC 9001 §9.2): a stream the client
         * opens early arrives as [com.ditchoom.io.Arrival.Early], a handle with no read verbs until the
         * app waits for the handshake ([com.ditchoom.io.Arrival.Early.confirmed]) or vouches for a replay
         * ([com.ditchoom.io.Arrival.Early.acceptReplay]). A datagram the client sends
         * as 0-RTT reaches no receive until the handshake completed, and none of a handshake that never does.
         * The handler itself starts once 0-RTT is accepted, so work it does before reading can run for a
         * replayed handshake too. It starts with the client's certificate the resumed session carries, the
         * one [QuicTlsConfig.clientAuth] had checked when the session's ticket was issued.
         *
         * A client asks for 0-RTT per connection through [QuicClientOptions.resumption].
         */
        val earlyData: ServerEarlyData,
        /**
         * How many connections wait at once for the application to accept them, [AcceptQueueLength.Default] unless
         * set. While that many wait, a new client is refused with CONNECTION_REFUSED at its first packet and the server keeps nothing
         * of it. A connection that ends while it waits stays in the queue when it received something nobody read, and is accepted with that
         * and its end; one that holds nothing leaves the queue.
         *
         * New clients are refused the same way while 16 MiB arrived for the connections that wait, the open and the ended ones together. No open
         * connection is cut for that: each may go on sending until its window is full, so the most that waits is this number times [flowControl]'s
         * [FlowControl.initialMaxData] (10 MiB unless set), and a server that accepts slowly sets one of the two smaller. A connection that ends
         * while the ended ones alone hold 16 MiB is let go with what it received, and the observer is told ([EndedConnectionLetGo]).
         */
        val acceptQueue: AcceptQueueLength,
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
        override val trace: Tracing get() = shared.trace

        @ExperimentalMultipathApi override val multipath: QuicMultipath get() = shared.multipath
        override val handshakePacing: HandshakePacing get() = shared.handshakePacing
        override val handshakePolicy: HandshakePolicy get() = shared.handshakePolicy
        override val udpBatching: UdpBatching get() = shared.udpBatching
        override val incomingStreams: IncomingStreams get() = shared.incomingStreams
        override val abortCodes: QuicAbortCodes get() = shared.abortCodes

        private fun with(shared: SharedQuicOptions): QuicServerOptions = QuicServerOptions(shared, migration, earlyData, acceptQueue)

        @InternalQuicApi
        override fun withApplicationProtocols(applicationProtocols: List<ApplicationProtocol>): QuicServerOptions =
            with(shared.copy(applicationProtocols = applicationProtocols))

        override fun withFlowControl(flowControl: FlowControl): QuicServerOptions = with(shared.copy(flowControl = flowControl))

        override fun withCongestionControl(congestionControl: CongestionControl): QuicServerOptions =
            with(shared.copy(congestionControl = congestionControl))

        override fun withPacing(pacing: Pacing): QuicServerOptions = with(shared.copy(pacing = pacing))

        override fun withIdleTimeout(idleTimeout: IdleTimeout): QuicServerOptions = with(shared.copy(idleTimeout = idleTimeout))

        override fun withKeepAlive(keepAlive: KeepAlivePolicy): QuicServerOptions = with(shared.copy(keepAlive = keepAlive))

        override fun withCloseLinger(closeLinger: QuicCloseLinger): QuicServerOptions = with(shared.copy(closeLinger = closeLinger))

        override fun withMaxUdpPayloadSize(maxUdpPayloadSize: ByteCount): QuicServerOptions =
            with(shared.copy(maxUdpPayloadSize = maxUdpPayloadSize))

        override fun withInitialCongestionWindow(initialCongestionWindow: InitialCongestionWindow): QuicServerOptions =
            with(shared.copy(initialCongestionWindow = initialCongestionWindow))

        override fun withActiveConnectionIdLimit(activeConnectionIdLimit: Long): QuicServerOptions =
            with(shared.copy(activeConnectionIdLimit = activeConnectionIdLimit))

        override fun withPmtuDiscovery(pmtuDiscovery: PmtuDiscovery): QuicServerOptions = with(shared.copy(pmtuDiscovery = pmtuDiscovery))

        override fun withGrease(grease: Grease): QuicServerOptions = with(shared.copy(grease = grease))

        override fun withDatagrams(datagrams: DatagramSupport): QuicServerOptions = with(shared.copy(datagrams = datagrams))

        @ExperimentalSansIoApi
        override fun withTrace(trace: Tracing): QuicServerOptions = with(shared.copy(trace = trace))

        @ExperimentalMultipathApi
        override fun withMultipath(multipath: QuicMultipath): QuicServerOptions = with(shared.copy(multipath = multipath))

        override fun withHandshakePacing(handshakePacing: HandshakePacing): QuicServerOptions =
            with(shared.copy(handshakePacing = handshakePacing))

        override fun withHandshakePolicy(handshakePolicy: HandshakePolicy): QuicServerOptions =
            with(shared.copy(handshakePolicy = handshakePolicy))

        override fun withUdpBatching(udpBatching: UdpBatching): QuicServerOptions = with(shared.copy(udpBatching = udpBatching))

        override fun withIncomingStreams(incomingStreams: IncomingStreams): QuicServerOptions =
            with(shared.copy(incomingStreams = incomingStreams))

        override fun withAbortCodes(abortCodes: QuicAbortCodes): QuicServerOptions = with(shared.copy(abortCodes = abortCodes))

        /** This value with [migration]. */
        fun withMigration(migration: ServerMigration): QuicServerOptions = QuicServerOptions(shared, migration, earlyData, acceptQueue)

        /** This value with [earlyData]. */
        fun withEarlyData(earlyData: ServerEarlyData): QuicServerOptions = QuicServerOptions(shared, migration, earlyData, acceptQueue)

        /** This value with [acceptQueue]. */
        fun withAcceptQueue(acceptQueue: AcceptQueueLength): QuicServerOptions =
            QuicServerOptions(shared, migration, earlyData, acceptQueue)

        override fun toString(): String = "QuicServerOptions($shared, migration=$migration, earlyData=$earlyData, acceptQueue=$acceptQueue)"

        companion object {
            internal fun having(shared: SharedQuicOptions): QuicServerOptions = Default.with(shared)

            /** Every option at its default. */
            val Default: QuicServerOptions =
                QuicServerOptions(
                    shared = SharedQuicOptions.Default,
                    migration = MigrationPolicy.Manual,
                    earlyData = ServerEarlyData.Refused,
                    acceptQueue = AcceptQueueLength.Default,
                )
        }
    }

/** A server's options with everything both roles have as these options have it, the application protocols too: for a program that is client and server. */
@InternalQuicApi
fun QuicOptions.forServer(): QuicServerOptions =
    when (this) {
        is QuicServerOptions -> this
        is QuicClientOptions ->
            QuicServerOptions.having(shared).withMigration(
                when (val moves = migration) {
                    is ServerMigration -> moves
                    MigrationPolicy.Automatic -> MigrationPolicy.Manual
                },
            )
    }
