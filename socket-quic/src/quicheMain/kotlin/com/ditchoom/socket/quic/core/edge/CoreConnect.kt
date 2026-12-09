@file:OptIn(com.ditchoom.socket.quic.InternalQuicApi::class, com.ditchoom.socket.udp.ExperimentalDatagramApi::class)

package com.ditchoom.socket.quic.core.edge

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.codec.DEFAULT_MAX_FRAME_BYTES
import com.ditchoom.buffer.flow.ReadPolicy
import com.ditchoom.buffer.flow.WritePolicy
import com.ditchoom.socket.quic.QuicCloseCircumstance
import com.ditchoom.socket.quic.QuicOptions
import com.ditchoom.socket.quic.QuicPreSendHold.TraceFactory
import com.ditchoom.socket.quic.QuicheApi
import com.ditchoom.socket.quic.RouteSource
import com.ditchoom.socket.quic.UdpSocketChannelFactory
import com.ditchoom.socket.quic.core.conn.AccessGuard
import com.ditchoom.socket.quic.core.conn.ClientTokens
import com.ditchoom.socket.quic.core.conn.FlightSize
import com.ditchoom.socket.quic.core.conn.MismatchResponse
import com.ditchoom.socket.quic.core.conn.accessGuardOfThisPlatform
import com.ditchoom.socket.quic.core.loop.Loops
import com.ditchoom.socket.quic.core.sched.HandlerChoice
import com.ditchoom.socket.quic.core.udp.DatagramBatchIo
import com.ditchoom.socket.quic.core.udp.SocketBuffers
import com.ditchoom.socket.quic.resolveNetworkMonitor
import com.ditchoom.socket.quic.tuning.UdpBatching

/**
 * Connects to [host]:[port] (an address literal) on the run-to-completion core and returns once the handshake
 * completed and the server passed [verifyServer]. Setup that opens files, sockets and native libraries runs on the [setupLane], off the caller's thread, so a
 * caller on a main dispatcher is never blocked; the handshake wait parks on the caller's own context. The connection
 * owns its socket, bound to the address the route to the peer leaves from, and shares a loop thread, the one of [loops]
 * with the fewest connections; the socket ends with the connection.
 * [wrapIo] may wrap the socket's batch interface, which a test uses to see which thread sends and receives;
 * [routeSource] answers where the route to the peer leaves from, which a test uses to move it.
 */
internal suspend fun coreConnect(
    host: String,
    port: Int,
    serverName: String,
    options: QuicOptions,
    factory: BufferFactory,
    api: QuicheApi,
    deadline: ConnectDeadline,
    readPolicy: ReadPolicy,
    writePolicy: WritePolicy,
    wrapIo: (DatagramBatchIo) -> DatagramBatchIo = { it },
    loops: Loops = Loops.Shared,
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
    handlers: HandlerChoice = HandlerChoice.Auto,
    maxFrameBytes: Int = DEFAULT_MAX_FRAME_BYTES,
): CoreClient {
    // Before the setup lane, a socket or a file: a connect whose option values cannot be honoured opens nothing.
    verdictOn(options, radios = radios).orRefuse()
    ride.pinVerdict(options.migration).orRefuse()
    val peerHost = peerHostFor(host)
    val sized = ride.optionsFor(options.sizedBy(datagramSize))
    val capture =
        when (val made = traceCaptureWithin(sized, deadline)) {
            is Kept.Got -> made.value
            is Kept.Late -> raise(Raised.ConnEnded(deadline.passedBeforeAnySend(TraceFactory)), QuicCloseCircumstance.HandshakeFailed)
        }
    // The wait for the lane is the connect's too: a deadline that passes while the lane is busy ends the connect, and the
    // lane releases a setup that finishes after it. The lane never starts the connection, so such a connect sent nothing.
    val radioWait = RadioWait()
    val ask = RouteAsk(resolveNetworkMonitor(sized.networkMonitor), routeSource)
    val ready =
        when (
            val answer =
                OnSetupLane.within(deadline.remaining(), UnstartedClient::release) {
                    connectOnLane(
                        capture,
                        radioWait,
                        ask,
                        host,
                        peerHost,
                        port,
                        serverName,
                        sized,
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
                    )
                }
        ) {
            is LaneAnswer.Done -> answer.value
            is LaneAnswer.Late -> raise(radioWait.lateEnd(deadline, answer.held), QuicCloseCircumstance.HandshakeFailed)
        }
    val started = ready.client
    var setup: ClientSetup = ClientSetup.Started(started)
    try {
        ready.start()
        return started.established(serverName, sized, deadline.budget()).also { setup = ClientSetup.Established }
    } finally {
        setup.endFailed()
    }
}
