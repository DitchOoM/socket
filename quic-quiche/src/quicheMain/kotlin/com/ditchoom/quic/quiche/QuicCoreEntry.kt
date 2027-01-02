package com.ditchoom.quic.quiche

import com.ditchoom.address.BindAddress
import com.ditchoom.address.BindTo
import com.ditchoom.address.Dial
import com.ditchoom.address.Host
import com.ditchoom.address.IpAddress
import com.ditchoom.address.LocalPort
import com.ditchoom.address.Port
import com.ditchoom.address.SocketAddress
import com.ditchoom.address.Stack
import com.ditchoom.buffer.BufferFactory
import com.ditchoom.io.Clocks
import com.ditchoom.quic.EarlyQuicConnection
import com.ditchoom.quic.NoTrustAnchorsException
import com.ditchoom.quic.QuicClientOptions
import com.ditchoom.quic.QuicCloseException
import com.ditchoom.quic.QuicConnect
import com.ditchoom.quic.QuicConnection
import com.ditchoom.quic.QuicConnectionEnd
import com.ditchoom.quic.QuicListener
import com.ditchoom.quic.QuicRefusal
import com.ditchoom.quic.QuicRefusedException
import com.ditchoom.quic.QuicServe
import com.ditchoom.quic.QuicServerOptions
import com.ditchoom.quic.QuicSocketFault
import com.ditchoom.quic.QuicTlsConfig
import com.ditchoom.quic.hadNoWay
import com.ditchoom.quic.quicBufferFactory
import com.ditchoom.quic.quiche.core.edge.ConnectDeadline
import com.ditchoom.quic.quiche.core.edge.CoreLoopsClosed
import com.ditchoom.quic.quiche.core.edge.CoreQuicConnection
import com.ditchoom.quic.quiche.core.edge.OnSetupLane
import com.ditchoom.quic.quiche.core.edge.Serves
import com.ditchoom.quic.quiche.core.edge.connectOnTheCore
import com.ditchoom.quic.quiche.core.edge.connectOverLent
import com.ditchoom.quic.quiche.core.edge.connectOverLink
import com.ditchoom.quic.quiche.core.edge.publicEnd
import com.ditchoom.quic.quiche.core.edge.serveOnTheCore
import com.ditchoom.quic.quiche.core.edge.serveOverLent
import com.ditchoom.quic.quiche.core.edge.serveOverLink
import com.ditchoom.quic.quiche.core.loop.Loops
import com.ditchoom.quic.quiche.core.loop.platformLinks
import com.ditchoom.quic.trust.PeerCertificate
import com.ditchoom.quic.trust.PeerCertificateSupport
import com.ditchoom.transport.DeviceNetwork
import com.ditchoom.transport.ExperimentalDatagramApi
import com.ditchoom.transport.TransportConfig
import com.ditchoom.transport.TransportException
import com.ditchoom.transport.TransportFailure
import com.ditchoom.transport.datagram.AnyPeerDatagramChannel
import com.ditchoom.transport.deviceNetwork
import com.ditchoom.transport.stagedIfManaged
import kotlinx.coroutines.CancellationException
import kotlin.time.Duration

// The core's entry for connectQuic and serveQuic, which applications call. Each connection and
// listener takes its memory from the injected factory (TransportConfig.bufferFactory, BufferPool.io by default), whose buffers quiche reads and writes in place. A connection
// outcome is answered as a value here; only a cancellation and a programming error raise.

/** Whether this platform can mint a [PeerCertificate], through the platform's own certificate backend. */
internal expect val corePeerCertificates: PeerCertificateSupport

/** `connectQuic` on the core: [to]'s endpoints raced, the winner handed out once its handshake completed. */
internal suspend fun connectQuicOnCore(
    to: Dial,
    options: QuicClientOptions,
    transport: TransportConfig,
    timeout: Duration,
): QuicConnect<QuicConnection> = connected(to, options, transport, timeout)

/** `connectQuic`'s block form on the core; what [block] throws reaches the caller as it is. */
internal suspend fun <R> connectQuicOnCore(
    to: Dial,
    options: QuicClientOptions,
    transport: TransportConfig,
    timeout: Duration,
    block: suspend (QuicConnection) -> R,
): QuicConnect<R> =
    when (val connect = connected(to, options, transport, timeout)) {
        is QuicConnect.NotConnected -> connect
        is QuicConnect.Connected -> QuicConnect.Connected(connect.value.asBlock(block), connect.race)
    }

/** `serveQuic` on the core; on a dual-stack wildcard the port is owned for IPv4 as well ([Ipv4Half]). */
internal suspend fun serveQuicOnCore(
    at: BindTo,
    tls: QuicTlsConfig,
    options: QuicServerOptions,
    transport: TransportConfig = TransportConfig.Default,
    memory: BufferFactory = transport.quicBufferFactory(),
): QuicServe<QuicListener<QuicConnection>> = servedOnCore(Serves.Confirmed, at, tls, options, transport, memory)

/** [serveQuicOnCore], accepting 0-RTT: every connection of the listener is an [EarlyQuicConnection]. */
internal suspend fun serveEarlyQuicOnCore(
    at: BindTo,
    tls: QuicTlsConfig,
    options: QuicServerOptions,
    transport: TransportConfig = TransportConfig.Default,
    memory: BufferFactory = transport.quicBufferFactory(),
): QuicServe<QuicListener<EarlyQuicConnection>> = servedOnCore(Serves.Early, at, tls, options, transport, memory)

private suspend fun <C : QuicConnection> servedOnCore(
    serves: Serves<C>,
    at: BindTo,
    tls: QuicTlsConfig,
    options: QuicServerOptions,
    transport: TransportConfig,
    memory: BufferFactory,
): QuicServe<QuicListener<C>> =
    when (val wanted = at.address) {
        is BindAddress.AnyAddress ->
            when (wanted.stack) {
                Stack.Dual -> servedOnBothHalves(serves, at, tls, options, transport, memory)
                Stack.V4Only, Stack.V6Only -> served(serves, at, tls, options, transport, memory)
            }
        is BindAddress.Loopback -> served(serves, at, tls, options, transport, memory)
        // `::` and `0.0.0.0` named as an address are the wildcard all the same: a dual-stack socket binds either as `::`.
        is BindAddress.At ->
            if (wanted.address.isUnspecified()) {
                servedOnBothHalves(
                    serves,
                    at,
                    tls,
                    options,
                    transport,
                    memory,
                )
            } else {
                served(serves, at, tls, options, transport, memory)
            }
    }

private fun IpAddress.isUnspecified(): Boolean =
    when (this) {
        is IpAddress.V4 -> bits == 0
        is IpAddress.V6 -> hi == 0L && lo == 0L
    }

/**
 * A serve on the dual-stack wildcard at [at] whose IPv4 half no other socket holds: the port is drawn from the IPv4 table first, and drawn
 * again, a bounded number of times, when the IPv6 half of a drawn port turns out to be taken.
 */
private suspend fun <C : QuicConnection> servedOnBothHalves(
    serves: Serves<C>,
    at: BindTo,
    tls: QuicTlsConfig,
    options: QuicServerOptions,
    transport: TransportConfig,
    memory: BufferFactory,
): QuicServe<QuicListener<C>> {
    val requested =
        when (val p = at.port) {
            LocalPort.Ephemeral -> 0
            is LocalPort.At -> p.port.number
        }
    var draws = if (requested == 0) WILDCARD_DRAWS else 1
    while (true) {
        val half =
            try {
                OnSetupLane.run { ipv4HalfOf(netStack.platformLinks(), requested) }
            } catch (refused: QuicRefusedException) {
                return QuicServe.Refused(refused.refusal)
            }
        val bindPort =
            when (half) {
                is Ipv4Half.Free -> half.port
                is Ipv4Half.NotProbed -> half.port
                is Ipv4Half.Held -> return QuicServe.Failed(QuicSocketFault.OpenRefused(NativeSocketRefusal(SocketRefusal.EAddrInUse)))
            }
        // A port nobody drew (0, on a kernel that does not probe) is the system's own pick at the bind.
        val on = if (bindPort == 0) LocalPort.Ephemeral else LocalPort.At(Port(bindPort))
        val served = served(serves, BindTo(at.address, on), tls, options, transport, memory)
        draws--
        if (draws == 0 || !inUse(served)) return served
    }
}

private fun inUse(served: QuicServe<*>): Boolean {
    val failed = served as? QuicServe.Failed ?: return false
    val fault = failed.fault as? QuicSocketFault.OpenRefused ?: return false
    val refused = fault.thrown as? NativeSocketRefusal ?: return false
    return refused.refusal == SocketRefusal.EAddrInUse
}

private suspend fun <C : QuicConnection> served(
    serves: Serves<C>,
    at: BindTo,
    tls: QuicTlsConfig,
    options: QuicServerOptions,
    transport: TransportConfig,
    memory: BufferFactory,
): QuicServe<QuicListener<C>> = servedOrWhyNot { serveOnTheCore(serves, at, tls, options, memory, transport) }

/** A serve on the core, its every outcome a value: the listener, the refused option, or the socket that could not be opened. */
internal suspend fun <C : QuicConnection> servedOrWhyNot(serve: suspend () -> QuicServe<QuicListener<C>>): QuicServe<QuicListener<C>> =
    try {
        serve()
    } catch (refused: QuicRefusedException) {
        QuicServe.Refused(refused.refusal)
    } catch (thrown: Exception) {
        when (val refusal = socketOpenRefusalOf(thrown)) {
            is SocketOpenRefusal.Refused -> QuicServe.Failed(refusal.fault)
            SocketOpenRefusal.NotARefusal -> throw thrown
        }
    }

/** How many ephemeral ports a dual-stack wildcard serve draws before it answers the last bind's refusal. */
private const val WILDCARD_DRAWS = 8

/** `serveQuic`'s block form on the core: the listener closes when [block] ends, and what [block] throws reaches the caller. */
internal suspend fun <R> serveQuicOnCore(
    at: BindTo,
    tls: QuicTlsConfig,
    options: QuicServerOptions,
    transport: TransportConfig = TransportConfig.Default,
    memory: BufferFactory = transport.quicBufferFactory(),
    block: suspend (QuicListener<QuicConnection>) -> R,
): QuicServe<R> =
    when (val serving = serveQuicOnCore(at, tls, options, transport, memory)) {
        is QuicServe.NotServing -> serving
        is QuicServe.Serving -> {
            val listener = serving.value
            try {
                QuicServe.Serving(block(listener))
            } finally {
                kotlinx.coroutines.withContext(kotlinx.coroutines.NonCancellable) { listener.closeAll() }
            }
        }
    }

/**
 * A raced connect on the core, its every outcome a value: the end of the last candidate's attempt (a refused server
 * certificate's with the check's reason), or no usable path for a name with no address or no route.
 */
private suspend fun connected(
    to: Dial,
    options: QuicClientOptions,
    transport: TransportConfig,
    timeout: Duration,
): QuicConnect<CoreQuicConnection> =
    answered {
        connectOnTheCore(
            to,
            options,
            transport,
            ConnectDeadline.after(timeout, transport.clocks),
            transport.quicBufferFactory(),
            loops = Loops.Shared,
        )
    }.asThisDeviceSays()

/** This answer with the device's own word on its network, where the peer had no way and nobody said yet why. */
internal suspend fun <T> QuicConnect<T>.asThisDeviceSays(network: suspend () -> DeviceNetwork = ::deviceNetwork): QuicConnect<T> =
    if (this is QuicConnect.Failed && this.network == DeviceNetwork.Unsaid && end.hadNoWay) QuicConnect.Failed(end, network()) else this

/**
 * `connectQuic` over [channel] on the core: a channel the caller bound and keeps, such as the handle `QuicClaim` gives of a port it
 * shares with ICE and STUN (`share { claim(QuicClaim) }`). The connection dials [peer] once, presents [identity], and
 * runs with GREASE of the fixed bit off (RFC 9443 section 3). It never closes [channel] and never moves off it: closing
 * the connection leaves the port serving everything else on it. A channel carries one QUIC role at a time: while a
 * connection or listener holds it, another connect or serve on it is refused with [QuicRefusal.InUse.Channel].
 */
@OptIn(ExperimentalDatagramApi::class)
internal suspend fun connectQuicOnCore(
    channel: AnyPeerDatagramChannel,
    peer: SocketAddress,
    identity: Host,
    options: QuicClientOptions,
    timeout: Duration,
    clocks: Clocks,
    transport: TransportConfig = TransportConfig.Default,
    memory: BufferFactory = transport.quicBufferFactory(),
): QuicConnect<QuicConnection> =
    answered {
        connectOverLent(
            channel,
            peer,
            identity,
            options,
            ConnectDeadline.after(timeout, clocks),
            memory.stagedIfManaged(),
            loops = Loops.Shared,
            transport = transport,
        )
    }

/**
 * `serveQuic` over [channel] on the core: the listener reads and writes a channel the caller bound and keeps, runs with
 * GREASE of the fixed bit off, and never closes [channel]; closing the listener leaves the port serving everything else.
 * A channel carries one QUIC role at a time, as for [connectQuicOnCore] over a channel.
 */
@OptIn(ExperimentalDatagramApi::class)
internal suspend fun serveQuicOnCore(
    channel: AnyPeerDatagramChannel,
    tls: QuicTlsConfig,
    options: QuicServerOptions,
    transport: TransportConfig = TransportConfig.Default,
    memory: BufferFactory = transport.quicBufferFactory(),
): QuicServe<QuicListener<QuicConnection>> =
    servedOrWhyNot { serveOverLent(Serves.Confirmed, channel, tls, options, memory.stagedIfManaged(), transport) }

/** [serveQuicOnCore] over [channel], accepting 0-RTT. */
@OptIn(ExperimentalDatagramApi::class)
internal suspend fun serveEarlyQuicOnCore(
    channel: AnyPeerDatagramChannel,
    tls: QuicTlsConfig,
    options: QuicServerOptions,
    transport: TransportConfig = TransportConfig.Default,
    memory: BufferFactory = transport.quicBufferFactory(),
): QuicServe<QuicListener<EarlyQuicConnection>> =
    servedOrWhyNot { serveOverLent(Serves.Early, channel, tls, options, memory.stagedIfManaged(), transport) }

/** A connect on the core, its every outcome a value; see [connected]. */
internal suspend fun answered(connect: suspend () -> QuicConnect<CoreQuicConnection>): QuicConnect<CoreQuicConnection> =
    try {
        connect()
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (ended: QuicCloseException) {
        QuicConnect.Failed(ended.end)
    } catch (refused: QuicRefusedException) {
        QuicConnect.Refused(refused.refusal)
    } catch (rootless: NoTrustAnchorsException) {
        QuicConnect.Refused(QuicRefusal.Platform.NoSystemRoots(rootless.searched))
    } catch (unknown: TransportException) {
        when (val failure = unknown.failure) {
            is TransportFailure.UnknownHost -> QuicConnect.NameNotResolved(failure)
            is TransportFailure.Connect.NotAllowed -> QuicConnect.NotAllowed(failure)
            is TransportFailure.Connect.NoAllowedNetwork -> QuicConnect.NoAllowedNetwork(failure)
            else -> throw unknown
        }
    } catch (unrouted: UnresolvedRouteSourceException) {
        QuicConnect.Failed(unroutedEnd(unrouted.reason))
    } catch (stopped: CoreLoopsClosed) {
        QuicConnect.Failed(stopped.publicEnd())
    } catch (thrown: Exception) {
        when (val refusal = socketOpenRefusalOf(thrown)) {
            is SocketOpenRefusal.Refused -> QuicConnect.Failed(QuicConnectionEnd.Network.SocketFailed(refusal.fault))
            SocketOpenRefusal.NotARefusal -> throw thrown
        }
    }

/** [connectQuicOnCore] over what the caller gave: a channel it lent, or a link it made. */
@OptIn(ExperimentalDatagramApi::class)
internal suspend fun connectQuicOnCore(
    over: QuicOver,
    peer: SocketAddress,
    identity: Host,
    options: QuicClientOptions,
    timeout: Duration,
    clocks: Clocks,
    transport: TransportConfig = TransportConfig.Default,
    memory: BufferFactory = transport.quicBufferFactory(),
): QuicConnect<QuicConnection> =
    when (over) {
        is QuicOver.Channel -> connectQuicOnCore(over.channel, peer, identity, options, timeout, clocks, transport, memory)
        is QuicOver.Link ->
            answered {
                connectOverLink(
                    over.link,
                    over.local,
                    peer,
                    identity,
                    options,
                    ConnectDeadline.after(timeout, clocks),
                    memory.stagedIfManaged(),
                    loops = Loops.Shared,
                    transport = transport,
                )
            }
    }

/** [serveQuicOnCore] over what the caller gave. */
@OptIn(ExperimentalDatagramApi::class)
internal suspend fun serveQuicOnCore(
    over: QuicOver,
    tls: QuicTlsConfig,
    options: QuicServerOptions,
    transport: TransportConfig = TransportConfig.Default,
    memory: BufferFactory = transport.quicBufferFactory(),
): QuicServe<QuicListener<QuicConnection>> =
    when (over) {
        is QuicOver.Channel -> serveQuicOnCore(over.channel, tls, options, transport, memory)
        is QuicOver.Link ->
            servedOrWhyNot {
                serveOverLink(Serves.Confirmed, over.link, over.local, tls, options, memory.stagedIfManaged(), transport)
            }
    }

/** [serveEarlyQuicOnCore] over what the caller gave. */
@OptIn(ExperimentalDatagramApi::class)
internal suspend fun serveEarlyQuicOnCore(
    over: QuicOver,
    tls: QuicTlsConfig,
    options: QuicServerOptions,
    transport: TransportConfig = TransportConfig.Default,
    memory: BufferFactory = transport.quicBufferFactory(),
): QuicServe<QuicListener<EarlyQuicConnection>> =
    when (over) {
        is QuicOver.Channel -> serveEarlyQuicOnCore(over.channel, tls, options, transport, memory)
        is QuicOver.Link ->
            servedOrWhyNot {
                serveOverLink(Serves.Early, over.link, over.local, tls, options, memory.stagedIfManaged(), transport)
            }
    }
