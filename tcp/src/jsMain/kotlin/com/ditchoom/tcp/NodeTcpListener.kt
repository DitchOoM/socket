@file:OptIn(InternalSocketApi::class)

package com.ditchoom.tcp

import com.ditchoom.address.Backlog
import com.ditchoom.address.BindAddress
import com.ditchoom.address.BindTo
import com.ditchoom.address.IpAddress
import com.ditchoom.address.IpFamily
import com.ditchoom.address.IpParse
import com.ditchoom.address.LocalPort
import com.ditchoom.address.Port
import com.ditchoom.address.Stack
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.wrapNodeBuffer
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.Where
import com.ditchoom.sansio.tell
import com.ditchoom.tcp.forAccepted
import com.ditchoom.transport.AcceptFailed
import com.ditchoom.transport.HandshakeRefused
import com.ditchoom.transport.HandshakesTurnedAway
import com.ditchoom.transport.InternalSocketApi
import com.ditchoom.transport.PlatformDetail
import com.ditchoom.transport.SocketOperation
import com.ditchoom.transport.TlsFault
import com.ditchoom.transport.TransportException
import com.ditchoom.transport.TransportFailure
import com.ditchoom.transport.acceptEnd
import com.ditchoom.transport.nodeModule
import com.ditchoom.transport.tls.Tls
import kotlinx.coroutines.channels.SendChannel
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

@OptIn(InternalSocketApi::class, ExperimentalSansIoApi::class)
internal class NodeTcpListener(
    private val config: TcpConfig = TcpConfig.Default,
) : PlatformTcpListener,
    TlsTerminatingServer {
    /** The Node server this listener accepts on once bound. */
    internal var server: Server? = null

    /** What ends each running accept flow, for a [close] that does not wait for the server's own `close` event. */
    private val flowEnds = mutableListOf<() -> Unit>()

    /**
     * Connections Node accepted that no collector of [bind]'s flow took. Half-open, they stay up after the client's end
     * (nothing here ends them), so [close] destroys them: Node's `close` waits for every connection.
     */
    private val untaken = mutableSetOf<Socket>()

    override suspend fun bind(
        at: BindTo,
        backlog: Backlog,
    ): Flow<TcpConnection> {
        val port =
            when (val wanted = at.port) {
                LocalPort.Ephemeral -> 0
                is LocalPort.At -> wanted.port.number
            }
        // Node binds every address when it is given none: the dual-stack wildcard; the rest name their one address.
        val host: String? =
            when (val wanted = at.address) {
                is BindAddress.AnyAddress ->
                    when (wanted.stack) {
                        Stack.Dual -> null
                        Stack.V4Only -> "0.0.0.0"
                        Stack.V6Only -> "::"
                    }
                is BindAddress.Loopback -> if (wanted.family == IpFamily.V4) "127.0.0.1" else "::1"
                is BindAddress.At ->
                    when (val address = nodeAddress(wanted.address, NodeHost.running, ::nodeInterfaces)) {
                        is NodeAddress.Text -> address.text
                        is NodeAddress.NoInterface -> throw noSuchZone(address.zone.toString())
                    }
            }
        val queued =
            when (backlog) {
                Backlog.OsDefault -> 0
                is Backlog.AtMost -> backlog.connections
            }
        val tlsConfig = config.serverTls
        // Found unusable here, at bind: an identity Node cannot read never reaches a connection.
        val judge = if (tlsConfig == null) ClientJudge.Node else NodeServerTls.judgeFor(tlsConfig)
        val server = if (tlsConfig == null) halfOpenServer() else tlsServer(NodeServerTls.options(tlsConfig, config.connectTimeout, judge))
        // With TLS a connection is the handshaken one: `secureConnection`; the raw `connection` before it is the handshake's.
        val accepted = if (tlsConfig == null) "connection" else "secureConnection"
        if (tlsConfig != null) trackHandshakes(server, tlsConfig)
        // Node accepts without limit; what waits for a collector is bounded by the backlog asked for, as the kernel's queue is.
        val waitingLimit = if (queued > 0) queued else DEFAULT_BACKLOG
        // First of the listeners: a collector's, if one runs, takes the connection back out.
        server.on<Socket>(accepted) { clientSocket ->
            if (collectors == 0 && untaken.size >= waitingLimit) {
                // The queue is full and nobody takes from it: the surplus is refused (reset), where a kernel would drop the SYN.
                clientSocket.on("error") { _ -> }
                clientSocket.destroy()
                return@on
            }
            untaken.add(clientSocket)
            // A peer that resets before any collector took its connection: an `error` nobody listens to is an uncaught exception
            // that ends the process, and no collector is handed a socket that is already gone.
            clientSocket.on("error") { _ -> }
            clientSocket.on("close") { _ -> untaken.remove(clientSocket) }
        }
        val flow =
            callbackFlow {
                collectors++
                // What arrived before this collector started is its first connections, in the order of arrival, through the same
                // steps as a later one. No event runs between this and the listener below, so none is taken twice or missed.
                untaken.toList().forEach { admit(it, tlsConfig, judge, channel) }
                server.on<Socket>(accepted) { admit(it, tlsConfig, judge, channel) }
                // A server already closed (an earlier collection ended it) has nothing more to accept.
                if (server.listening != true) channel.close()
                server.on("close") {
                    channel.close()
                }
                val ending: () -> Unit = { channel.close() }
                flowEnds.add(ending)
                awaitClose {
                    collectors--
                    flowEnds.remove(ending)
                    destroyAllConnections()
                    // Only what this flow added: a `close` racing this end waits on the server's `close` event.
                    server.removeAllListeners(accepted)
                    server.unref()
                    server.close { }
                }
            }

        try {
            val binding = WhileDialing.Binding(if (port > 0) LocalPort.At(Port(port)) else LocalPort.Ephemeral)
            if (port > 0 && OverlapGuard.running == OverlapGuard.ProbeFirst) requirePortNotHeldElsewhere(port, binding)
            server.listenSuspend(port, host, queued, binding)
        } catch (e: Throwable) {
            server.removeAllListeners()
            server.unref()
            server.close { }
            throw refusedForItsZone(at.address, e)
        }
        this@NodeTcpListener.server = server
        // What Node tells of an accept that failed once the listener is up (libuv hands the errno of an accept that is not "none ready"
        // to the server's `error` event) is told to the observer; the listener goes on. Nothing is told of what Node does not say:
        // libuv answers EMFILE and ENFILE itself, by accepting the connection with a reserved descriptor and closing it, so a
        // connection dropped for want of a descriptor is invisible here (docs/docs/platforms/nodejs.md).
        server.on<Any>("error") { error ->
            config.watch.tell {
                AcceptFailed(
                    NO_REMOTE_PORT,
                    acceptEnd(wrapNodeError(error, WhileDialing.Not(SocketOperation.Accept))),
                    Where.Server(port().number),
                )
            }
        }
        return flow
    }

    /** Collectors of the flows [bind] returned, running now; with none, what arrives waits in [untaken]. */
    private var collectors = 0

    /**
     * Hands one accepted connection to [sink] as a [NodeSocket], for a connection that arrived while a collector ran and for each
     * that waited for one. The claim on [untaken] makes it once only. A connection already destroyed (reset or closed while it
     * waited, its `close` event not yet delivered) is not handed out, and a TLS one is judged as it always was: client certificate,
     * then the negotiated protocol.
     */
    private fun admit(
        clientSocket: Socket,
        tlsConfig: TlsServerConfig?,
        judge: ClientJudge,
        sink: SendChannel<NodeSocket>,
    ) {
        if (!untaken.remove(clientSocket)) return
        if (clientSocket.asDynamic().destroyed == true) return
        val negotiated =
            if (tlsConfig == null) {
                Tls.None
            } else {
                // What Node did not judge in the handshake is judged here, before the app has the connection.
                val sent = NodeServerTls.sentBy(clientSocket, tlsConfig.clientAuth)
                val refusal =
                    NodeServerTls.refusalAfterHandshake(clientSocket, tlsConfig.clientAuth, sent, judge, config.clocks.wall.now())
                if (refusal != null) {
                    refuse(clientSocket, refusal)
                    return
                }
                try {
                    NodeServerTls.negotiated(clientSocket, tlsConfig, sent)
                } catch (e: TransportException) {
                    if (e.failure !is TlsFault) throw e
                    refuse(clientSocket, e)
                    return
                }
            }
        val nodeSocket = NodeSocket(config.forAccepted())
        nodeSocket.acceptedTls = negotiated
        nodeSocket.isClosed = false
        nodeSocket.netSocket = clientSocket
        clientSocket.applyTcpOptions(config.options)
        nodeSocket.hearAccepted(clientSocket)
        // A flow already ending takes no more: this connection is closed alone, not thrown from Node's event loop.
        if (sink.trySend(nodeSocket).isFailure) {
            clientSocket.destroy()
        }
    }

    /**
     * Destroys what no collector took and the handshakes in flight: they have nothing owed. The connections a collector took stay
     * as they are, as Node's own `server.close()` keeps them: their owners end them, as on every other platform.
     */
    private fun destroyAllConnections() {
        untaken.forEach { it.destroy() }
        untaken.clear()
        handshaking.keys.toList().forEach {
            it.destroy()
            handshakeOver(it)
        }
        places.ended()
    }

    /** Connections whose TLS handshake has not finished, so [close] can end them and the cap on them can hold. */
    private val handshaking = mutableMapOf<Socket, NodeHandshake>()

    /** Who gets one of the [MAX_PENDING_HANDSHAKES]. */
    private val places by lazy(LazyThreadSafetyMode.NONE) {
        HandshakePlaces<NodeHandshake>(told = { count -> config.watch.tell { HandshakesTurnedAway(count, Where.Server(port().number)) } })
    }

    /** The connection [raw] in its handshake. */
    private class NodeHandshake(
        val raw: Socket,
    ) : HandshakingClient(clientKeyOf(raw)) {
        /** Node reads for the handshake by itself and says how much it read, which is asked when somebody has to make room. */
        fun look() {
            val read = raw.asDynamic().bytesRead
            if (read == 0) waits() else heard()
        }
    }

    private fun handshakeOver(raw: Socket) {
        handshaking.remove(raw)?.let {
            it.finished().let { }
            places.leave(it)
        }
    }

    /** [handshakeOver] for the TCP socket under [tls], if Node still knows it. */
    private fun handshakeOverUnder(tls: dynamic) {
        val under = tls._parent
        if (under != null) handshakeOver(under.unsafeCast<Socket>())
    }

    /** Whether [raw] has a place now; the one that made room for it is gone. */
    private fun placed(raw: Socket): Boolean {
        val newcomer = NodeHandshake(raw)
        if (handshaking.size >= MAX_PENDING_HANDSHAKES) handshaking.values.forEach { it.look() }
        when (val admitted = places.admit(newcomer)) {
            Admission.Placed -> Unit
            Admission.NoRoom -> return false
            is Admission.InPlaceOf -> {
                val gone = admitted.turnedAway.raw
                handshakeOver(gone)
                gone.asDynamic()[TURNED_AWAY] = true
                gone.destroy()
            }
        }
        handshaking[raw] = newcomer
        return true
    }

    /**
     * Counts handshakes in flight, of which [HandshakePlaces] lets [MAX_PENDING_HANDSHAKES] run at once, and reports each one that fails
     * as [HandshakeRefused] while the listener goes on.
     */
    private fun trackHandshakes(
        server: Server,
        tls: TlsServerConfig,
    ) {
        val handshaking = handshaking
        // The TCP socket beneath each TLS connection, found again by the peer's address once the handshake is done: the TLS socket
        // cannot be reset, the socket beneath can ([resetOrDestroy]).
        val transports = mutableMapOf<String, Socket>()
        server.on<Socket>("connection") { raw ->
            if (!placed(raw)) {
                raw.on("error") { _ -> }
                raw.destroy()
            } else {
                // Gone with the socket once it is destroyed, and the observer wants it.
                raw.asDynamic().ditchoomRemotePort = raw.remotePort
                val peer = "${raw.remoteAddress}:${raw.remotePort}"
                transports[peer] = raw
                raw.on("close") { _ ->
                    handshakeOver(raw)
                    if (transports[peer] === raw) transports.remove(peer)
                }
            }
        }
        server.on<Socket>("secureConnection") { socket ->
            handshakeOverUnder(socket)
            transports.remove("${socket.remoteAddress}:${socket.remotePort}")?.let { socket.asDynamic()[TRANSPORT] = it }
        }
        server.asDynamic().on("tlsClientError") { error: dynamic, socket: dynamic ->
            handshakeOverUnder(socket)
            // One that made room for another was counted there: its end is no refusal.
            val under: dynamic = socket._parent
            if (under == null || under[TURNED_AWAY] != true) {
                refuse(socket.unsafeCast<Socket>(), NodeServerTls.failure(error, socket, tls, config.connectTimeout))
            }
        }
    }

    /** Ends [socket], whose handshake failed or whose client certificate is refused, and tells the observer; the listener goes on. */
    private fun refuse(
        socket: Socket,
        failure: TransportException,
    ) {
        val remote = (socket.asDynamic()._parent?.ditchoomRemotePort ?: socket.asDynamic().remotePort) as? Int ?: -1
        socket.removeAllListeners()
        socket.on("error") { _ -> }
        socket.destroy()
        config.watch.tell { HandshakeRefused(remote, failure, Where.Server(port().number)) }
    }

    override fun isListening() = server?.listening ?: false

    override fun port(): Port = server?.address()?.port?.let { Port(it) } ?: throw TcpException(TcpFailure.ListenerNotBound)

    /**
     * Stops listening. The connections it accepted go on with their owners. It does not wait for them: Node's own `close` event
     * waits for every connection to be gone, which would hold this close, and each accept flow, until then. The listener's handle
     * is closed at once, so the port is free when this returns.
     */
    override suspend fun close() {
        val server = server ?: return
        if (!isListening()) return
        destroyAllConnections()
        flowEnds.toList().forEach { it() }
        server.close { }
        server.unref()
    }
}

internal suspend fun Server.listenSuspend(
    port: Int,
    host: String?,
    backlog: Int,
    binding: WhileDialing.Binding,
) {
    suspendCancellableCoroutine { cont ->
        // Handle errors (e.g., port already in use): by Node's error code, at a listen
        on<Any>("error") { error ->
            if (!cont.isCompleted) {
                cont.resumeWithException(wrapNodeError(error, binding))
            }
        }

        if (host != null && port != -1) {
            listen(port, host, backlog) {
                if (!cont.isCompleted) {
                    cont.resume(Unit)
                }
            }
        } else if (port != -1) {
            listen(port, backlog = backlog) {
                if (!cont.isCompleted) {
                    cont.resume(Unit)
                }
            }
        } else if (host != null) {
            listen(host = host, backlog = backlog) {
                if (!cont.isCompleted) {
                    cont.resume(Unit)
                }
            }
        } else {
            listen(backlog = backlog) {
                if (!cont.isCompleted) {
                    cont.resume(Unit)
                }
            }
        }
        cont.invokeOnCancellation {
            removeAllListeners()
            unref()
            close { }
        }
    }
}

/**
 * Refuses a named [port] that another listener holds on any address this one could overlap.
 *
 * Node's `listen` sets SO_REUSEADDR (on Windows no option), and on Darwin and Windows the bind lets a wildcard and a specific address
 * share a port: the newcomer
 * takes every connection to the overlapped address and the first listener is silently deaf. An exact duplicate is still
 * refused, so a listen on each of the two addresses a client of this host dials, every address and IPv4 loopback, finds a
 * holder of either. Each is closed unaccepted, which leaves no TIME_WAIT. Only where [OverlapGuard.ProbeFirst]: Linux
 * refuses a true overlap in `listen`, and a probe there also refuses a listener on an address the bind does not overlap.
 *
 * @throws SocketIOException when a probe is refused.
 */
private suspend fun requirePortNotHeldElsewhere(
    port: Int,
    binding: WhileDialing.Binding,
) {
    for (address in listOf(null, "127.0.0.1")) {
        val probe = halfOpenServer()
        try {
            probe.listenSuspend(port, address, 0, binding)
        } catch (e: TransportException) {
            // Darwin asks privilege for a listen on a specific address below 1024 and for none on every address, so a normal user's
            // probe of 127.0.0.1 there is refused for what it is, not for a holder: the real listen decides what the caller may do.
            if (address == null || e.failure !is TransportFailure.Listen.PermissionDenied) throw e
        } finally {
            suspendCancellableCoroutine { cont ->
                probe.removeAllListeners()
                probe.unref()
                probe.close { if (cont.isActive) cont.resume(Unit) }
            }
        }
    }
}

/**
 * [refused], or that the address's zone is no interface of this machine. libuv drops a zone name it does not know and binds the bare
 * link-local address, which Linux refuses with EINVAL: an errno with other reasons, so the interfaces are asked and the errno is not read.
 */
private fun refusedForItsZone(
    asked: BindAddress,
    refused: Throwable,
): Throwable =
    if (refused is TransportException && asked is BindAddress.At && zoneIsMissing(asked.address, nodeInterfaces())) {
        noSuchZone(asked.address.toString().substringAfter('%'))
    } else {
        refused
    }

private fun noSuchZone(zone: String): TransportException =
    TransportException(TransportFailure.Listen.AddressNotLocal(PlatformDetail.Text("Node lists no interface $zone")))

/**
 * A `net` server whose connections stay half-open: a client's end ends reads only, and ours is sent separately. Its connections have
 * no-delay from the moment they are accepted.
 */
private fun halfOpenServer(): Server = nodeModule("net").createServer(js("({ allowHalfOpen: true, noDelay: true })")).unsafeCast<Server>()

/** A `tls` server whose connections stay half-open, as [halfOpenServer]'s do; it hands each over once its handshake is done. */
private fun tlsServer(options: dynamic): Server = nodeModule("tls").createServer(options).unsafeCast<Server>()

/** Marks a TCP socket whose handshake made room for another. */
private const val TURNED_AWAY = "ditchoomTurnedAway"

/** Whose connection [raw] is: Node knows no address of one that ended meanwhile. */
private fun clientKeyOf(raw: Socket): ClientKey =
    when (val parsed = IpAddress.parse(raw.remoteAddress ?: return ClientKey.Untold)) {
        is IpParse.Parsed -> ClientKey.of(parsed.address)
        is IpParse.Invalid -> ClientKey.Untold
    }

/** Node's own default backlog, used where the caller asked for none. */
private const val DEFAULT_BACKLOG = 511

/** The peer's port of an accept that failed before a connection existed. */
private const val NO_REMOTE_PORT = 0

/** An accepted connection hears its [clientSocket] from now on. */
internal fun NodeSocket.hearAccepted(clientSocket: Socket) {
    // The first `data` listener starts the flow: what the peer sent, and its end, while the connection waited come now.
    clientSocket.on("data") { data ->
        val buffer = PlatformBuffer.wrapNodeBuffer(data)
        received(clientSocket, buffer, buffer.remaining())
    }
    // The client's end: reads drain what came before it, then end; this side may still write.
    clientSocket.on("end") { _ -> endIncoming(TransportException(TransportFailure.Closed.EndOfStream)) }
    clientSocket.on("close") { _ ->
        clientSocket.removeAllListeners()
        clientSocket.on("error") { _ -> }
        // No error came first, so the peer closed gracefully.
        endIncoming(TransportException(TransportFailure.Closed.EndOfStream))
        isClosed = true
    }
    clientSocket.on("error") { e ->
        clientSocket.removeAllListeners()
        clientSocket.on("error") { _ -> }
        lostTo(wrapNodeError(e, WhileDialing.Not(SocketOperation.Read)))
        isClosed = true
    }
}
