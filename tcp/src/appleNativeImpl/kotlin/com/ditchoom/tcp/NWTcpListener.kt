package com.ditchoom.tcp

import com.ditchoom.address.Backlog
import com.ditchoom.address.BindAddress
import com.ditchoom.address.BindTo
import com.ditchoom.address.IpFamily
import com.ditchoom.address.LocalPort
import com.ditchoom.address.Port
import com.ditchoom.address.Stack
import com.ditchoom.tcp.forAccepted
import com.ditchoom.tcp.nwhelpers.SocketErrorTypePosix
import com.ditchoom.tcp.nwhelpers.nw_helper_create_listener
import com.ditchoom.tcp.nwhelpers.nw_helper_listen_port_probe
import com.ditchoom.tcp.nwhelpers.nw_helper_listener_cancel
import com.ditchoom.tcp.nwhelpers.nw_helper_listener_port
import com.ditchoom.tcp.nwhelpers.nw_helper_listener_set_new_connection_handler
import com.ditchoom.tcp.nwhelpers.nw_helper_listener_set_state_handler
import com.ditchoom.tcp.nwhelpers.nw_helper_listener_start
import com.ditchoom.tcp.nwhelpers.nw_helper_remote_port
import com.ditchoom.tcp.nwhelpers.nw_helper_set_state_handler
import com.ditchoom.tcp.nwhelpers.nw_helper_start
import com.ditchoom.transport.InternalSocketApi
import com.ditchoom.transport.IoFault
import com.ditchoom.transport.PlatformDetail
import com.ditchoom.transport.SocketOperation
import com.ditchoom.transport.TransportException
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.IntVar
import kotlinx.cinterop.alloc
import kotlinx.cinterop.convert
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.ptr
import kotlinx.cinterop.toKString
import kotlinx.cinterop.value
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.suspendCancellableCoroutine
import platform.Network.nw_listener_t
import platform.darwin.sysctlbyname
import platform.posix.EACCES
import platform.posix.EADDRINUSE
import platform.posix.EADDRNOTAVAIL
import platform.posix.EMFILE
import platform.posix.ENFILE
import platform.posix.strerror
import kotlin.concurrent.AtomicInt
import kotlin.concurrent.Volatile
import kotlin.coroutines.Continuation
import kotlin.coroutines.resume
import kotlin.coroutines.suspendCoroutine

/**
 * Server socket implementation using Apple's Network.framework.
 *
 * Accepts incoming connections and returns zero-copy socket wrappers.
 */
@OptIn(ExperimentalForeignApi::class, InternalSocketApi::class)
internal class NWTcpListener(
    private val config: TcpConfig = TcpConfig.Default,
) : PlatformTcpListener,
    TcpListenerDiagnostics,
    TlsTerminatingServer {
    private var listener: nw_listener_t = null

    /** Port probes, listen attempts, listener states and each arriving connection's states; see [NwStateTrace]. */
    private val trace = NwStateTrace("NW listener")

    override fun diagnostics(): String = trace.render()

    private var acceptChannel: Channel<NWSocketWrapper>? = null

    /** What every accepted connection's TLS handshake uses; null for a plain server. Set once, by [bind]. */
    private var tls: AppleServerTls? = null

    /** The handshakes in flight: their cap, timers and refusals. */
    private val handshakes = AppleServerHandshakes(config) { listener?.let { nw_helper_listener_port(it).toInt() } ?: 0 }

    @Volatile
    private var listenerReady = false

    /** The one address (and family) a listener is limited to; an empty [host] is every address of both families. */
    private class ListenOn(
        val host: String,
        val ipVersion: Int,
    )

    private fun listenOn(at: BindTo): ListenOn =
        when (val wanted = at.address) {
            is BindAddress.AnyAddress ->
                when (wanted.stack) {
                    Stack.Dual -> ListenOn("", 0)
                    Stack.V4Only -> ListenOn("0.0.0.0", 4)
                    Stack.V6Only -> ListenOn("::", 6)
                }
            is BindAddress.Loopback -> if (wanted.family == IpFamily.V6) ListenOn("::1", 0) else ListenOn("127.0.0.1", 0)
            // With its zone: a link-local address is one interface's.
            is BindAddress.At -> ListenOn(wanted.address.toString(), 0)
        }

    // The listener's local endpoint is the address [at] names and its port, so it takes connections to that address alone; with no
    // address named (the wildcard, both families) it takes every one.
    override suspend fun bind(
        at: BindTo,
        backlog: Backlog,
    ): Flow<TcpConnection> {
        val port =
            when (val wanted = at.port) {
                LocalPort.Ephemeral -> 0
                is LocalPort.At -> wanted.port.number
            }
        // Network.framework accepts on its own and keeps no queue: the ones that wait for the collector wait here. One that finds no room
        // is closed, as macOS resets a client past a listener's queue.
        val waiting =
            when (backlog) {
                Backlog.OsDefault -> Channel.UNLIMITED
                is Backlog.AtMost -> backlog.connections
            }
        // A started nw_connection_t must be cancelled (connection.h: "a connection that has been started
        // must be cancelled"), so a socket that never reaches a consumer is closed rather than dropped.
        val channel = Channel<NWSocketWrapper>(waiting, onUndeliveredElement = { it.closeInternal() })
        // The identity is made (and a config this platform cannot serve refused) before anything listens.
        tls = config.serverTls?.let { AppleServerTls.of(it) }
        acceptChannel = channel
        val ephemeral = port <= 0
        val on = listenOn(at)
        val binding = WhileDialing.Binding(at.port)
        try {
            // Why the last draw was refused, for the fault that reports all of them refused.
            var last: IoFault = IoFault.PortUnavailable(Port(Port.MIN), PlatformDetail.of("no port was drawn"))
            repeat(MAX_EPHEMERAL_LISTEN_ATTEMPTS) {
                val (probed, drawn, step) =
                    memScoped {
                        val drawnVar = alloc<IntVar>()
                        val stepVar = alloc<IntVar>()
                        val result = nw_helper_listen_port_probe(if (ephemeral) 0 else port, on.host, drawnVar.ptr, stepVar.ptr)
                        Triple(result, drawnVar.value, stepVar.value)
                    }
                trace.mark(
                    if (probed >
                        0
                    ) {
                        "port probe: $probed free in both families"
                    } else {
                        "port probe: port $drawn step $step errno ${-probed}"
                    },
                )
                if (probed <= 0) {
                    // The drawn port's IPv4 half is held: draw another. A named port is refused, and so is a bind that drew none.
                    if (!ephemeral || -probed != EADDRINUSE || drawn <= 0) throw probeRefused(binding, -probed)
                    last =
                        IoFault.PortUnavailable(Port(drawn), PlatformDetail.of("${probeStepOf(step)}: ${strerror(-probed)?.toKString()}"))
                    return@repeat
                }
                when (val start = listen(probed, channel, binding, on)) {
                    is ListenStart.Ready -> {
                        this.listener = start.listener
                        return channel.receiveAsFlow()
                    }
                    // The port can be taken between the probe's close and the listen. Any port both
                    // families agree on is right for an ephemeral request, so draw again.
                    is ListenStart.Failed -> {
                        if (!ephemeral || !start.addressInUse) throw start.error
                        last =
                            IoFault.PortUnavailable(Port(probed), PlatformDetail.of("listener start: ${strerror(EADDRINUSE)?.toKString()}"))
                    }
                }
            }
            throw TransportException(IoFault.NoEphemeralPort(MAX_EPHEMERAL_LISTEN_ATTEMPTS, systemEphemeralRange(), last))
        } catch (e: Throwable) {
            channel.close()
            throw e
        }
    }

    /*
     * Why the port is probed before NW listens on it.
     *
     * An NW listener is dual-stack `::`, and on Darwin that does not own the IPv4 half of its port: a
     * plain `AF_INET` socket already holding `0.0.0.0:P` lets the dual-stack listen on `P` succeed, and
     * then every connection to `127.0.0.1:P` goes to that other socket. With an ephemeral port this is
     * invisible: NW draws it from the IPv6 table, so it can hand out a port whose IPv4 half belongs to
     * another process. The connect to `127.0.0.1` then completes against a stranger, and this listener
     * never hears of it — a TLS client waits for a ServerHello that never comes. (`:udp` binds
     * the same way and for the same reason; see its `wildcardPortOwnedForIpv4`.)
     *
     * So `nw_helper_listen_port_probe` draws an ephemeral port from the IPv6 table and then proves its
     * IPv4 half free with a throwaway `AF_INET` bind, closing both before the listener binds. It does
     * not draw from the IPv4 table: that allocator hands out ports in sequence and does not see
     * IPv6-only holders (a `::1` connection, a V6ONLY socket), and under load eight draws in a row all
     * collided with them. A named port whose IPv4 half is held is refused, rather than becoming a
     * listener that is open and deaf over IPv4.
     */
    private fun probeStepOf(step: Int): String =
        when (step) {
            1 -> "IPv6 draw"
            2 -> "IPv4 wildcard bind"
            else -> "IPv4 loopback bind"
        }

    /** The range the system draws ephemeral ports from (`net.inet.ip.portrange`), or none when it cannot be read. */
    private fun systemEphemeralRange(): PlatformDetail =
        memScoped {
            val first = alloc<IntVar>()
            val last = alloc<IntVar>()
            val size = alloc<platform.posix.size_tVar>()
            size.value = 4.convert()
            val readFirst = sysctlbyname("net.inet.ip.portrange.first", first.ptr, size.ptr, null, 0.convert()) == 0
            size.value = 4.convert()
            val readLast = sysctlbyname("net.inet.ip.portrange.last", last.ptr, size.ptr, null, 0.convert()) == 0
            if (readFirst && readLast) PlatformDetail.of(" from ${first.value} to ${last.value}".trim()) else PlatformDetail.None
        }

    /** How one listener start ended. A failed listener has already been cancelled. */
    private sealed interface ListenStart {
        class Ready(
            val listener: nw_listener_t,
        ) : ListenStart

        class Failed(
            val error: TransportException,
            /** NW reported `EADDRINUSE`: the port is held by another socket. */
            val addressInUse: Boolean,
        ) : ListenStart
    }

    /** Starts one listener on [port] and suspends until it is ready or cannot become ready. */
    private suspend fun listen(
        port: Int,
        channel: Channel<NWSocketWrapper>,
        binding: WhileDialing.Binding,
        on: ListenOn,
    ): ListenStart {
        val serverTls = tls
        val nwListener =
            (
                if (serverTls ==
                    null
                ) {
                    nw_helper_create_listener(port, config.options.noDelay, config.options.keepAlive, on.host, on.ipVersion)
                } else {
                    serverTls.createListener(port, config.options, on.host, on.ipVersion)
                }
            )
                ?: throw TransportException(IoFault.ListenerNotConfigured)

        // Set new connection handler — each accepted connection gets a state handler
        // to wait until it's ready before sending to the channel.
        // Connection state: 0=invalid, 1=waiting, 2=preparing, 3=ready, 4=failed, 5=cancelled
        trace.mark("listen on $port")
        nw_helper_listener_set_new_connection_handler(nwListener) { conn ->
            if (serverTls != null) {
                handshakes.accept(conn, serverTls, channel)
                return@nw_helper_listener_set_new_connection_handler
            }
            val arrival = "connection from remote port ${nw_helper_remote_port(conn)}"
            trace.mark("$arrival arrived")
            // NW calls this on a concurrent queue. Once the connection is handed out, the socket owns
            // it: cancelling it here when the peer resets made the socket's pending read report
            // ECANCELED, as if this side had closed, instead of the peer's ECONNRESET.
            val handedOut = AtomicInt(0)
            val release = NwConnectionRelease(conn)
            nw_helper_set_state_handler(conn) { state, errorDomain, errorCode, errorDesc, nwEntryNs ->
                trace.connectionState(arrival, state, errorDomain, errorCode, errorDesc, nwEntryNs.toLong())
                when (state) {
                    3 -> { // ready
                        if (handedOut.compareAndSet(0, 1)) {
                            val clientSocket = NWSocketWrapper(config.forAccepted())
                            clientSocket.adopt(conn, release)
                            clientSocket.connectionReady = true
                            channel.handOut(clientSocket)
                        }
                    }
                    1, 4 -> { // waiting or failed before it was ever handed out
                        if (handedOut.value == 0) {
                            release.cancelGracefully()
                        } else if (state == 4) {
                            release.failed(
                                NWSocketWrapper.mapSocketException(
                                    errorDomain,
                                    errorDesc,
                                    WhileDialing.Not(SocketOperation.Write),
                                    errorCode,
                                ),
                            )
                        }
                    }
                }
            }
            nw_helper_start(conn)
        }

        // Listener state: 0=invalid, 1=waiting, 2=ready, 3=failed, 4=cancelled
        // NW calls this on a concurrent queue: the start is settled exactly once.
        val settled = AtomicInt(0)
        val start: ListenStart =
            try {
                suspendCancellableCoroutine<ListenStart> { continuation ->
                    nw_helper_listener_set_state_handler(nwListener) { state, errorDomain, errorCode, errorDesc, nwEntryNs ->
                        trace.listenerState(state, errorDomain, errorCode, errorDesc, nwEntryNs.toLong())
                        when (state) {
                            2 -> { // ready
                                listenerReady = true
                                if (settled.compareAndSet(0, 1)) continuation.resume(ListenStart.Ready(nwListener))
                            }
                            3 -> { // failed: a port held by another socket is POSIX EADDRINUSE
                                listenerReady = false
                                if (settled.compareAndSet(0, 1)) {
                                    val error = NWSocketWrapper.mapSocketException(errorDomain, errorDesc, binding, errorCode)
                                    val inUse = errorDomain == SocketErrorTypePosix && errorCode == EADDRINUSE
                                    continuation.resume(ListenStart.Failed(error, inUse))
                                } else {
                                    channel.close() // a listener that was ready has died
                                }
                            }
                            4 -> { // cancelled
                                if (listener === nwListener) {
                                    listenerReady = false
                                    channel.close()
                                }
                            }
                        }
                    }

                    nw_helper_listener_start(nwListener)
                }
            } catch (e: Throwable) {
                nw_helper_listener_cancel(nwListener)
                throw e
            }
        if (start is ListenStart.Failed) nw_helper_listener_cancel(nwListener)
        return start
    }

    override fun isListening(): Boolean = listenerReady

    override fun port(): Port =
        listener?.let { Port(nw_helper_listener_port(it).toInt()) } ?: throw TcpException(TcpFailure.ListenerNotBound)

    override suspend fun close() {
        val channel = acceptChannel
        acceptChannel = null
        channel?.let {
            it.close()
            // Connections that were ready but never reached a consumer die with the server: nothing
            // else will ever hold them, and an un-cancelled one stays open for the peer.
            while (true) it.tryReceive().getOrNull()?.closeInternal() ?: break
        }
        val nwListener = listener ?: return
        suspendCoroutine { continuation ->
            val cancelled = ListenerCancelSettle(continuation)

            nw_helper_listener_set_state_handler(nwListener) { state, errorDomain, errorCode, errorDesc, nwEntryNs ->
                trace.listenerState(state, errorDomain, errorCode, errorDesc, nwEntryNs.toLong())
                if (state == 4) { // cancelled
                    listenerReady = false
                    cancelled.on()
                }
            }

            nw_helper_listener_cancel(nwListener)

            // If already not ready (never started or already cancelled), complete immediately
            if (!listenerReady) {
                cancelled.on()
            }
        }
        listener = null
    }

    private companion object {
        /** Ports an ephemeral listen draws before giving up; a collision is rare. */
        const val MAX_EPHEMERAL_LISTEN_ATTEMPTS = 8
    }
}

/**
 * Resumes a `close()` waiting for its listener to report `cancelled`, exactly once.
 *
 * Two parties can reach the resume: the NW state handler, on a concurrent queue, and the closer
 * itself, which resumes at once when the listener is already not ready. When the `cancelled` callback
 * is delivered before `nw_helper_listener_cancel` returns, both run together; a plain "completed" flag
 * let both read `false` and both resume, and Kotlin/Native aborts the process on the second resume.
 * Same shape as the UDP module's `NwConnectSettle`: a CAS before the resume.
 */
internal class ListenerCancelSettle(
    private val continuation: Continuation<Unit>,
) {
    private val settled = AtomicInt(0)

    fun on() {
        if (settled.compareAndSet(0, 1)) continuation.resume(Unit)
    }
}

/**
 * Hands a ready connection's socket to the accept channel. When the channel is full (the backlog asked for), or closed (the server
 * closed, or its listener died, between the connection starting and becoming ready), nobody will ever
 * take the socket, and a started nw_connection_t that is not cancelled stays open for its peer.
 */
internal fun Channel<NWSocketWrapper>.handOut(socket: NWSocketWrapper) {
    if (trySend(socket).isFailure) socket.closeInternal()
}

/**
 * Why the port probe's bind was refused with [errno]. A bind that named no port has none to call unavailable, so its errno is mapped as any
 * bind's is; so are, with a named port, the errnos that say more than that the port cannot be had.
 */
@OptIn(ExperimentalForeignApi::class)
internal fun probeRefused(
    binding: WhileDialing.Binding,
    errno: Int,
): TransportException {
    val text = strerror(errno)?.toKString()
    val named = binding.port
    // X9 (in_pcb.c:995-1001,1047,847 @ xnu-12377.121.6): the first three are a bind's own.
    val saysMore = errno == EADDRINUSE || errno == EADDRNOTAVAIL || errno == EACCES || errno == EMFILE || errno == ENFILE
    return if (named is LocalPort.At && !saysMore) {
        TransportException(IoFault.PortUnavailable(named.port, PlatformDetail.of(text)))
    } else {
        NWSocketWrapper.mapSocketException(SocketErrorTypePosix, "POSIX error $errno: $text", binding, errno)
    }
}
