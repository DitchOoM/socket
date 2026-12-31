@file:OptIn(
    com.ditchoom.quic.InternalQuicApi::class,
    com.ditchoom.transport.ExperimentalDatagramApi::class,
    com.ditchoom.transport.InternalSocketApi::class,
)

package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.address.AllowedNetworks
import com.ditchoom.address.AroundVpn
import com.ditchoom.address.Host
import com.ditchoom.address.Port
import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.ByteCount
import com.ditchoom.buffer.codec.DEFAULT_MAX_FRAME_BYTES
import com.ditchoom.io.Deadline
import com.ditchoom.io.datagram.PeerKey
import com.ditchoom.network.NetworkMonitor
import com.ditchoom.network.shared
import com.ditchoom.quic.QuicClientOptions
import com.ditchoom.quic.QuicCloseCircumstance
import com.ditchoom.quic.QuicPreSendHold.TraceFactory
import com.ditchoom.quic.quiche.QuicheApi
import com.ditchoom.quic.quiche.RouteSource
import com.ditchoom.quic.quiche.UdpSocketChannelFactory
import com.ditchoom.quic.quiche.core.conn.AccessGuard
import com.ditchoom.quic.quiche.core.conn.ClientTokens
import com.ditchoom.quic.quiche.core.conn.FlightSize
import com.ditchoom.quic.quiche.core.conn.MismatchResponse
import com.ditchoom.quic.quiche.core.conn.accessGuardOfThisPlatform
import com.ditchoom.quic.quiche.core.loop.Loops
import com.ditchoom.quic.quiche.core.sched.HandlerChoice
import com.ditchoom.quic.quiche.core.sched.Hurry
import com.ditchoom.quic.quiche.core.udp.EndpointLinks
import com.ditchoom.quic.quiche.core.udp.SocketBuffers
import com.ditchoom.quic.quiche.trace.TraceMemory
import com.ditchoom.quic.quiche.trace.letGo
import com.ditchoom.quic.tuning.UdpBatching
import com.ditchoom.sansio.Watch
import com.ditchoom.sansio.Where
import com.ditchoom.transport.AttemptHint
import com.ditchoom.transport.ConnectRecorder
import com.ditchoom.transport.network.IntoVpn
import kotlinx.coroutines.currentCoroutineContext

/**
 * QUIC's own word on a VPN: no socket of it goes around one, neither the first one, nor a probe, a standby or a move, unless the app says so
 * ([com.ditchoom.transport.TransportConfig.withAroundVpn]). HTTP/3 and WebTransport run over it and so have the same.
 */
internal val QUIC_AROUND_VPN: AroundVpn = AroundVpn.Never

/**
 * Connects to [host]:[port] (an address, with the zone of a link-local one) on the run-to-completion core and returns once the handshake
 * completed and the server passed the check of [options]. Setup that opens files, sockets and native libraries runs on the [setupLane], off the caller's thread, so a
 * caller on a main dispatcher is never blocked; the handshake wait parks on the caller's own context. The connection
 * owns its socket, bound to the address the route to the peer leaves from, and shares a loop thread, the one of [loops]
 * with the fewest connections; the socket ends with the connection.
 * [wrapIo] may wrap the socket's batch interface, which a test uses to see which thread sends and receives;
 * [routeSource] answers where the route to the peer leaves from, which a test uses to move it; [reach] says whether the peer is this host,
 * which a test whose loopback peer stands for one over a network answers itself.
 */
internal suspend fun coreConnect(
    host: Host,
    port: Int,
    identity: Host,
    options: QuicClientOptions,
    factory: BufferFactory,
    api: QuicheApi,
    deadline: ConnectDeadline,
    readPolicy: Deadline,
    writePolicy: Deadline,
    wrapIo: (EndpointLinks) -> EndpointLinks = { it },
    loops: Loops,
    buffers: SocketBuffers = SocketBuffers.Default,
    flight: FlightSize = CLIENT_FLIGHT,
    routeSource: suspend (UdpSocketChannelFactory) -> RouteSource = probeTheRoute,
    batching: UdpBatching = options.udpBatching,
    ride: ClientRide = clientRideOfThisPlatform,
    datagramSize: DatagramSize = DatagramSize.Probed,
    tokens: ClientTokens = ClientTokens.NotKept,
    mismatch: MismatchResponse = MismatchResponse.Unpaced,
    access: AccessGuard = accessGuardOfThisPlatform,
    radios: RadioSource = radioSourceOfThisRuntime,
    networks: AllowedNetworks = AllowedNetworks.All,
    around: AroundVpn = QUIC_AROUND_VPN,
    into: IntoVpn = IntoVpn.WhenBetter,
    handlers: HandlerChoice = HandlerChoice.Auto,
    maxFrameBytes: ByteCount = DEFAULT_MAX_FRAME_BYTES,
    reach: (PeerKey) -> PeerReach = ::reachOf,
    network: suspend () -> NetworkMonitor = { NetworkMonitor.shared() },
): CoreClient {
    // Before the setup lane, a socket or a file: a connect whose option values cannot be honoured opens nothing.
    clientVerdictOn(options).orRefuse()
    // An observed connect names its connection and says who watches it: its recorder rides this coroutine's context, which the
    // setup lane's thread does not see.
    val recorder = currentCoroutineContext()[ConnectRecorder]
    val observe = recorder?.told ?: Watch.Off
    val linkName = recorder?.at ?: Where.Link("quic")
    // The endpoint's own tallies: the caller's when it made them, else new ones with this connect.
    val ledgers = endpointLedgers()
    // The address race this connect is an attempt of, if any: it hears that the network said port unreachable.
    val hurry = currentCoroutineContext()[AttemptHint]?.let { Hurry.Next(it) } ?: Hurry.Nobody
    val peerIp = peerAddressOf(host)
    // What the certificate is matched on, and what the session is kept under: the address without brackets or zone.
    val certificateHost = identity.certificateHost
    // Neither the long-lived connection nor a late setup task may keep the caller's key in its options.
    val sized = ride.optionsFor(options.withoutClientIdentity().sizedBy(datagramSize))
    val capture =
        when (val made = traceCaptureWithin(sized, deadline)) {
            is Kept.Got ->
                when (val how = made.value) {
                    is TraceMemory.Made.Ok -> how.value
                    is TraceMemory.Made.Refused -> refuse(how.refusal)
                }
            is Kept.Late -> raise(Raised.ConnEnded(deadline.passedBeforeAnySend(TraceFactory)), QuicCloseCircumstance.HandshakeFailed)
        }
    try {
        // The wait for the lane is the connect's too: a deadline that passes while the lane is busy ends the connect, and the
        // lane releases a setup that finishes after it. The lane never starts the connection, so such a connect sent nothing.
        val radioWait = RadioWait()
        val ask = RouteAsk(network(), routeSource)
        val credentials = ClientIdentityLoan.of(options.clientIdentity, factory)
        val tickets = CacheAsk.of(sized, identity, Port(port), credentials, deadline.clocks.monotonic, CacheTold(observe, linkName))
        val ready =
            try {
                val answer =
                    OnSetupLane.within(deadline.until, UnstartedClient::release) {
                        connectOnLane(
                            capture,
                            radioWait,
                            ask,
                            peerIp,
                            port,
                            identity,
                            sized,
                            credentials,
                            tickets,
                            networks,
                            around,
                            into,
                            datagramSize,
                            factory,
                            api,
                            deadline,
                            readPolicy,
                            writePolicy,
                            wrapIo,
                            loops,
                            buffers,
                            flight,
                            batching,
                            ride,
                            tokens,
                            mismatch,
                            access,
                            radios,
                            handlers,
                            maxFrameBytes,
                            observe,
                            linkName,
                            ledgers,
                            hurry,
                            reach,
                        )
                    }
                when (answer) {
                    is LaneAnswer.Done -> answer.value
                    is LaneAnswer.Late -> raise(radioWait.lateEnd(deadline, answer.held), QuicCloseCircumstance.HandshakeFailed)
                }
            } finally {
                tickets.close()
                if (credentials is ClientIdentityLoan.Presenting) credentials.finish()
            }
        val started = ready.client
        var setup: ClientSetup = ClientSetup.Started(started)
        try {
            ready.start()
            return started.established(certificateHost, sized, deadline.budget()).also { setup = ClientSetup.Established }
        } finally {
            setup.endFailed()
        }
    } finally {
        // The connection has a part of its own in the capture's memory, if there is one.
        capture.letGo()
    }
}
