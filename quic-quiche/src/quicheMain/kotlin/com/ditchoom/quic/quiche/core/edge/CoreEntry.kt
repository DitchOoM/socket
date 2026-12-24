@file:OptIn(com.ditchoom.transport.ExperimentalDatagramApi::class, InternalIoApi::class)

package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.address.BindTo
import com.ditchoom.address.Dial
import com.ditchoom.address.Host
import com.ditchoom.address.SocketAddress
import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.ByteCount
import com.ditchoom.io.Clocks
import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.heldUntilReturned
import com.ditchoom.quic.QuicCandidateRace
import com.ditchoom.quic.QuicCloseCircumstance
import com.ditchoom.quic.QuicConnect
import com.ditchoom.quic.QuicError
import com.ditchoom.quic.QuicOptions
import com.ditchoom.quic.QuicPreSendHold
import com.ditchoom.quic.QuicRacedConnect
import com.ditchoom.quic.QuicRefusal
import com.ditchoom.quic.QuicServe
import com.ditchoom.quic.QuicTlsConfig
import com.ditchoom.quic.quiche.QuicheApi
import com.ditchoom.quic.quiche.core.demux.ServerConfig
import com.ditchoom.quic.quiche.core.loop.Loops
import com.ditchoom.quic.quiche.core.time.MonotonicClock
import com.ditchoom.quic.quiche.resolveStreamReadPolicy
import com.ditchoom.quic.quiche.resolveStreamWritePolicy
import com.ditchoom.quic.quiche.toPathKey
import com.ditchoom.quic.raceEndpoints
import com.ditchoom.transport.DialTransport
import com.ditchoom.transport.Dialling
import com.ditchoom.transport.Shutdown
import com.ditchoom.transport.TransportConfig
import com.ditchoom.transport.admit
import com.ditchoom.transport.endpointsOf
import com.ditchoom.udp.AnyPeerDatagramChannel
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext

/** Loads the quiche binding of this platform, on the setup lane; the lane loads it once and keeps it. */
internal expect fun OnSetupLane.loadCoreQuicheApi(): QuicheApi

/**
 * Connects to [to] on the core, racing its endpoints; a connect whose options cannot be honoured is refused before
 * any name is resolved or socket opened. Each endpoint is one core connect; one that completes after the race
 * was decided is closed at once. [deadline] bounds the whole connect: a name not resolved by then ends it as never
 * sent, and each endpoint has what is left of it.
 */
internal suspend fun connectOnTheCore(
    to: Dial,
    options: QuicOptions,
    transport: TransportConfig,
    deadline: ConnectDeadline,
    factory: BufferFactory,
    radios: RadioSource = radioSourceOfThisRuntime,
    loops: Loops,
): QuicConnect<CoreQuicConnection> {
    when (val verdict = clientVerdictOn(options, radios = radios)) {
        is OptionVerdict.Refused -> return QuicConnect.Refused(verdict.refusal)
        is OptionVerdict.Honoured -> Unit
    }
    val candidates =
        when (val resolved = boundedOn(deadline.until) { transport.nameResolution.endpointsOf(to) }) {
            is OnClock.Done -> resolved.value
            is OnClock.Passed -> return QuicConnect.Failed(publicEndOf(deadline.passedBeforeAnySend(QuicPreSendHold.ResolvingName)))
        }
    // Nothing of the runtime loads before the options were honoured; the lane's wait is the connect's too.
    val api =
        when (val loaded = quicheApiWithin(deadline)) {
            is LaneAnswer.Done -> loaded.value
            is LaneAnswer.Late -> return QuicConnect.Failed(publicEndOf(deadline.passedBeforeAnySend(loaded.held)))
        }
    // One endpoint for the whole race: its candidates' sockets and connections are counted in the same tallies, the caller's when it made them.
    val ledgers = endpointLedgers()
    val raced =
        heldUntilReturned<CoreQuicConnection, QuicRacedConnect<CoreQuicConnection>>({ it.close(Shutdown.Immediate) }) { hold ->
            withContext(ledgers) {
                raceEndpoints(
                    to,
                    candidates,
                    transport,
                    close = { late: CoreQuicConnection -> late.close(Shutdown.Immediate) },
                    attempt = { endpoint ->
                        admitted(endpoint, to, transport, deadline)
                        connectOne(endpoint, to.identity, options, api, deadline, factory, radios, loops, transport.maxFrameBytes)
                    },
                ).also { hold(it.connection) }
            }
        }
    return QuicConnect.Connected(raced.connection, raced.candidateRace)
}

/** Returns once the config's dial check allows [endpoint]; its wait is the connect's, and one that outlasts it sent nothing. */
private suspend fun admitted(
    endpoint: SocketAddress,
    to: Dial,
    transport: TransportConfig,
    deadline: ConnectDeadline,
) {
    if (transport.dialling is Dialling.Unchecked) return
    when (boundedOn(deadline.until) { transport.admit(endpoint, to, DialTransport.Quic) }) {
        is OnClock.Done -> Unit
        OnClock.Passed ->
            raise(
                Raised.ConnEnded(deadline.passedBeforeAnySend(QuicPreSendHold.CheckingAddress)),
                QuicCloseCircumstance.HandshakeFailed,
            )
    }
}

/** One core connect to [endpoint], handed out once its handshake completed; a cancelled attempt leaves nothing open. */
private suspend fun connectOne(
    endpoint: SocketAddress,
    identity: Host,
    options: QuicOptions,
    api: QuicheApi,
    deadline: ConnectDeadline,
    factory: BufferFactory,
    radios: RadioSource,
    loops: Loops,
    maxFrameBytes: ByteCount,
): CoreQuicConnection {
    val client =
        coreConnect(
            loops = loops,
            radios = radios,
            host = endpoint.ip.toString(),
            port = endpoint.port.number,
            identity = identity,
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
            Handed.No -> client.connection.abandon(QuicError.NoError)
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
    channel: AnyPeerDatagramChannel,
    peer: SocketAddress,
    identity: Host,
    options: QuicOptions,
    deadline: ConnectDeadline,
    factory: BufferFactory,
    loops: Loops,
): QuicConnect<CoreQuicConnection> {
    // Before the claim and the lane: a connect whose options cannot be honoured touches neither.
    when (val verdict = clientVerdictOn(options, radios = radioSourceOfThisRuntime)) {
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
                host = peer.ip.toString(),
                port = peer.port.number,
                identity = identity,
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
        // The call owns the io it started, so a call that did not hand the connection over ends after the channel is free:
        // a claim no io took is let go here, and one the io took is the pump's to give back, which this waits for. The wait
        // cannot hang: the failed or cancelled connection closes its io, the io's close cancels the pump's receiver (a
        // suspended receive on a channel ends at once) and cancels its sender within the pump's drain bound, and the
        // third leaver then lets the claim go. It is NonCancellable so the cleanup is not itself cut short, which the
        // bound above keeps from delaying a cancel by more than that.
        if (handed == Handed.No) {
            lent.claim.entryFailed()
            withContext(NonCancellable) { lent.claim.awaitReleased() }
        }
    }
}

/**
 * Serves on [channel], which the caller lent and keeps. A channel that already carries a QUIC connection or listener is
 * refused ([QuicRefusal.InUse.Channel]); so is a serve whose options cannot be honoured, by [coreServeLent].
 */
internal suspend fun serveOverLent(
    channel: AnyPeerDatagramChannel,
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
                config = ServerConfig(clocks = Clocks.System),
                clock = MonotonicClock,
                stack = stack,
            )
        return QuicServe.Serving(CoreListener(server)).also { handed = Handed.Yes }
    } finally {
        if (handed == Handed.No) lent.claim.entryFailed()
    }
}

/** The quiche binding, loaded on the lane within what is left of [deadline]; it holds nothing to release. */
private suspend fun quicheApiWithin(deadline: ConnectDeadline): LaneAnswer<QuicheApi> =
    OnSetupLane.within(deadline.until, release = {}) { quicheApi }

/** Whether a connected attempt reached its caller. */
private enum class Handed { No, Yes }

/** Serves at [at] on the core; a serve whose options cannot be honoured is refused before any socket opens. */
internal suspend fun serveOnTheCore(
    at: BindTo,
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
        OnSetupLane.run { Triple(quicheApi, at.toPathKey(), netStack) }
    val server =
        coreServe(
            bind = bind,
            tls = tls,
            options = options,
            factory = factory,
            api = api,
            readPolicy = resolveStreamReadPolicy(options),
            writePolicy = resolveStreamWritePolicy(options),
            config = ServerConfig(clocks = Clocks.System),
            clock = MonotonicClock,
            stack = stack,
        )
    return QuicServe.Serving(CoreListener(server))
}

/** Serves at [at] with [pem] held in memory: its files are written for the bind only, and are gone once it returns. */
internal suspend fun serveOnTheCore(
    at: BindTo,
    pem: PemIdentity,
    options: QuicOptions,
    factory: BufferFactory,
): QuicServe<CoreListener> = pem.onFiles { tls -> serveOnTheCore(at, tls, options, factory) }
