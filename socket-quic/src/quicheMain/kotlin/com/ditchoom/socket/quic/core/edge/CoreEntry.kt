@file:OptIn(com.ditchoom.socket.udp.ExperimentalDatagramApi::class)

package com.ditchoom.socket.quic.core.edge

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.socket.TransportConfig
import com.ditchoom.socket.candidatesFor
import com.ditchoom.socket.quic.QuicCandidateRace
import com.ditchoom.socket.quic.QuicCloseChoice
import com.ditchoom.socket.quic.QuicConnect
import com.ditchoom.socket.quic.QuicEndpoint
import com.ditchoom.socket.quic.QuicError
import com.ditchoom.socket.quic.QuicOptions
import com.ditchoom.socket.quic.QuicPeer
import com.ditchoom.socket.quic.QuicPreSendHold
import com.ditchoom.socket.quic.QuicRefusal
import com.ditchoom.socket.quic.QuicServe
import com.ditchoom.socket.quic.QuicTlsConfig
import com.ditchoom.socket.quic.QuicheApi
import com.ditchoom.socket.quic.core.loop.Loops
import com.ditchoom.socket.quic.raceCandidates
import com.ditchoom.socket.quic.resolveStreamReadPolicy
import com.ditchoom.socket.quic.resolveStreamWritePolicy
import com.ditchoom.socket.quic.toPathKey
import com.ditchoom.socket.udp.AddressedDatagramChannel
import com.ditchoom.socket.udp.UdpSocket
import kotlinx.coroutines.withTimeoutOrNull

/** Loads the quiche binding of this platform, on the setup lane; the lane loads it once and keeps it. */
internal expect fun OnSetupLane.loadCoreQuicheApi(): QuicheApi

/**
 * Connects to [peer] on the core, racing its candidates; a connect whose options cannot be honoured is refused before
 * any name is resolved or socket opened. Each candidate is one core connect; a candidate that completes after the race
 * was decided is closed at once. [deadline] bounds the whole connect: a name not resolved by then ends it as never
 * sent, and each candidate has what is left of it.
 */
internal suspend fun connectOnTheCore(
    peer: QuicPeer,
    options: QuicOptions,
    transport: TransportConfig,
    deadline: ConnectDeadline,
    factory: BufferFactory,
    radios: RadioSource = radioSourceOfThisRuntime,
    loops: Loops = Loops.Shared,
): QuicConnect<CoreQuicConnection> {
    when (val verdict = verdictOn(options, radios = radios)) {
        is OptionVerdict.Refused -> return QuicConnect.Refused(verdict.refusal)
        is OptionVerdict.Honoured -> Unit
    }
    val candidates =
        when (peer) {
            is QuicPeer.Named ->
                withTimeoutOrNull(deadline.remaining()) {
                    transport.nameResolution.candidatesFor(peer.hostname).map { QuicEndpoint(it, peer.port) }
                } ?: return QuicConnect.Failed(publicEndOf(deadline.passedBeforeAnySend(QuicPreSendHold.ResolvingName)))
            is QuicPeer.Candidates -> peer.endpoints
        }
    // Nothing of the runtime loads before the options were honoured; the lane's wait is the connect's too.
    val api =
        when (val loaded = quicheApiWithin(deadline)) {
            is LaneAnswer.Done -> loaded.value
            is LaneAnswer.Late -> return QuicConnect.Failed(publicEndOf(deadline.passedBeforeAnySend(loaded.held)))
        }
    val raced =
        QuicPeer.Candidates(candidates, peer.serverName).raceCandidates(
            transport,
            close = { late: CoreQuicConnection -> late.close(QuicCloseChoice.Immediate()) },
            attempt = { endpoint ->
                connectOne(endpoint, peer.serverName, options, api, deadline, factory, radios, loops, transport.maxFrameBytes)
            },
        )
    return QuicConnect.Connected(raced.connection, raced.candidateRace)
}

/** One core connect to [endpoint], handed out once its handshake completed; a cancelled attempt leaves nothing open. */
private suspend fun connectOne(
    endpoint: QuicEndpoint,
    serverName: String,
    options: QuicOptions,
    api: QuicheApi,
    deadline: ConnectDeadline,
    factory: BufferFactory,
    radios: RadioSource,
    loops: Loops,
    maxFrameBytes: Int,
): CoreQuicConnection {
    val client =
        coreConnect(
            loops = loops,
            radios = radios,
            host = endpoint.address.ip,
            port = endpoint.port,
            serverName = serverName,
            options = options,
            factory = factory,
            api = api,
            deadline = deadline,
            readPolicy = resolveStreamReadPolicy(options),
            writePolicy = resolveStreamWritePolicy(options),
            maxFrameBytes = maxFrameBytes,
        )
    var handed = Handed.No
    try {
        return client.connection.public().also { handed = Handed.Yes }
    } finally {
        when (handed) {
            Handed.Yes -> Unit
            Handed.No -> client.connection.closeNow(QuicError.NoError)
        }
    }
}

/**
 * Connects to [peer] over [channel], which the caller lent and keeps, as on a port it shares with ICE and STUN: one
 * attempt, no race. The connection never closes the channel and never moves off it. A connect whose options cannot be
 * honoured is refused before it claims the channel or loads anything; a channel that already carries a QUIC connection or
 * listener is refused ([QuicRefusal.InUse.Channel]).
 */
internal suspend fun connectOverLent(
    channel: AddressedDatagramChannel,
    peer: QuicEndpoint,
    serverName: String,
    options: QuicOptions,
    deadline: ConnectDeadline,
    factory: BufferFactory,
    loops: Loops = Loops.Shared,
): QuicConnect<CoreQuicConnection> {
    // Before the claim and the lane: a connect whose options cannot be honoured touches neither.
    when (val verdict = verdictOn(options, radios = radioSourceOfThisRuntime)) {
        is OptionVerdict.Refused -> return QuicConnect.Refused(verdict.refusal)
        is OptionVerdict.Honoured -> Unit
    }
    val lent =
        when (val claimed = LentChannels.claim(channel)) {
            is Claimed.Lent -> claimed.channel
            is Claimed.InUse -> return QuicConnect.Refused(QuicRefusal.InUse.Channel)
        }
    var handed = Handed.No
    try {
        val ride = ClientRide.Lent(lent)
        when (val pinned = ride.pinVerdict(options.migration)) {
            is OptionVerdict.Refused -> return QuicConnect.Refused(pinned.refusal)
            is OptionVerdict.Honoured -> Unit
        }
        val api =
            when (val loaded = quicheApiWithin(deadline)) {
                is LaneAnswer.Done -> loaded.value
                is LaneAnswer.Late -> return QuicConnect.Failed(publicEndOf(deadline.passedBeforeAnySend(loaded.held)))
            }
        val client =
            coreConnect(
                host = peer.address.ip,
                port = peer.port,
                serverName = serverName,
                options = options,
                factory = factory,
                api = api,
                deadline = deadline,
                readPolicy = resolveStreamReadPolicy(options),
                writePolicy = resolveStreamWritePolicy(options),
                loops = loops,
                ride = ride,
            )
        return QuicConnect.Connected(client.connection.public(), QuicCandidateRace.Unopposed(peer)).also { handed = Handed.Yes }
    } finally {
        // A claim the io took is the io's to give back, once the connection has let go of the channel.
        if (handed == Handed.No) lent.claim.entryFailed()
    }
}

/**
 * Serves on [channel], which the caller lent and keeps. A channel that already carries a QUIC connection or listener is
 * refused ([QuicRefusal.InUse.Channel]); so is a serve whose options cannot be honoured, by [coreServeLent].
 */
internal suspend fun serveOverLent(
    channel: AddressedDatagramChannel,
    tls: QuicTlsConfig,
    options: QuicOptions,
    factory: BufferFactory,
): QuicServe<CoreListener> {
    val lent =
        when (val claimed = LentChannels.claim(channel)) {
            is Claimed.Lent -> claimed.channel
            is Claimed.InUse -> return QuicServe.Refused(QuicRefusal.InUse.Channel)
        }
    var handed = Handed.No
    try {
        val (api, stack) = OnSetupLane.run { quicheApi to netStack }
        val server =
            coreServeLent(
                lent,
                tls,
                options,
                factory,
                api,
                resolveStreamReadPolicy(options),
                resolveStreamWritePolicy(options),
                stack = stack,
            )
        return QuicServe.Serving(CoreListener(server)).also { handed = Handed.Yes }
    } finally {
        if (handed == Handed.No) lent.claim.entryFailed()
    }
}

/** The quiche binding, loaded on the lane within what is left of [deadline]; it holds nothing to release. */
private suspend fun quicheApiWithin(deadline: ConnectDeadline): LaneAnswer<QuicheApi> =
    OnSetupLane.within(deadline.remaining(), release = {}) { quicheApi }

/** Whether a connected attempt reached its caller. */
private enum class Handed { No, Yes }

/** Serves on [host]:[port] on the core; a serve whose options cannot be honoured is refused before any socket opens. */
internal suspend fun serveOnTheCore(
    port: Int,
    host: String,
    tls: QuicTlsConfig,
    options: QuicOptions,
    factory: BufferFactory,
): QuicServe<CoreListener> {
    // A server's socket is pinned to no radio.
    when (val verdict = verdictOn(options, radios = RadioSource.None)) {
        is OptionVerdict.Refused -> return QuicServe.Refused(verdict.refusal)
        is OptionVerdict.Honoured -> Unit
    }
    // The native library and the stack load on the lane, the first time any serve or connect asks for them.
    val (api, bind, stack) =
        OnSetupLane.run { Triple(quicheApi, UdpSocket.resolve(host, port).toPathKey(), netStack) }
    val server =
        coreServe(
            bind = bind,
            tls = tls,
            options = options,
            factory = factory,
            api = api,
            readPolicy = resolveStreamReadPolicy(options),
            writePolicy = resolveStreamWritePolicy(options),
            stack = stack,
        )
    return QuicServe.Serving(CoreListener(server))
}

/** Serves on [host]:[port] with [pem] held in memory: its files are written for the bind only, and are gone once it returns. */
internal suspend fun serveOnTheCore(
    port: Int,
    host: String,
    pem: PemIdentity,
    options: QuicOptions,
    factory: BufferFactory,
): QuicServe<CoreListener> = pem.onFiles { tls -> serveOnTheCore(port, host, tls, options, factory) }
