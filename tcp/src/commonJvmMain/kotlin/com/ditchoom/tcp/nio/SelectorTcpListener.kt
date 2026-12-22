@file:OptIn(InternalIoApi::class, ExperimentalSansIoApi::class)

package com.ditchoom.tcp.nio

import com.ditchoom.address.Backlog
import com.ditchoom.address.BindAddress
import com.ditchoom.address.BindTo
import com.ditchoom.address.LocalPort
import com.ditchoom.address.Port
import com.ditchoom.address.Stack
import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.loop.ChannelLoopGroup
import com.ditchoom.io.loop.Readiness
import com.ditchoom.io.loop.edge.ReadinessSeat
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.Where
import com.ditchoom.sansio.tell
import com.ditchoom.tcp.AcceptLoop
import com.ditchoom.tcp.AcceptPause
import com.ditchoom.tcp.Found
import com.ditchoom.tcp.JvmServerTls
import com.ditchoom.tcp.PlatformTcpListener
import com.ditchoom.tcp.TcpConfig
import com.ditchoom.tcp.TcpConnection
import com.ditchoom.tcp.TcpException
import com.ditchoom.tcp.TcpFailure
import com.ditchoom.tcp.TlsServerContexts
import com.ditchoom.tcp.TlsTerminatingServer
import com.ditchoom.tcp.WhileDialing
import com.ditchoom.tcp.admitFirstOpen
import com.ditchoom.tcp.forAccepted
import com.ditchoom.tcp.handOff
import com.ditchoom.tcp.handshakenFlow
import com.ditchoom.tcp.internal.nio.util.aClose
import com.ditchoom.tcp.internal.nio.util.bindEphemeralServerChannel
import com.ditchoom.tcp.internal.nio.util.requirePortNotHeldElsewhere
import com.ditchoom.tcp.internal.seat.SeatAcceptedTcpConnection
import com.ditchoom.tcp.offTheAndroidMainThread
import com.ditchoom.tcp.prepareFailureMapping
import com.ditchoom.tcp.preparingAccepted
import com.ditchoom.tcp.wrapJvmException
import com.ditchoom.transport.AcceptFailed
import com.ditchoom.transport.ClosedFault
import com.ditchoom.transport.HandshakeRefused
import com.ditchoom.transport.InternalSocketApi
import com.ditchoom.transport.PlatformDetail
import com.ditchoom.transport.SocketOperation
import com.ditchoom.transport.TransportException
import com.ditchoom.transport.TransportFailure
import com.ditchoom.transport.acceptEnd
import com.ditchoom.transport.heldUntilReturned
import com.ditchoom.transport.toInetSocketAddress
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.withContext
import java.io.IOException
import java.net.Inet6Address
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.nio.channels.ServerSocketChannel
import java.nio.channels.SocketChannel
import java.util.concurrent.atomic.AtomicReference
import kotlin.coroutines.cancellation.CancellationException

/**
 * A listener on plain NIO whose accepted connections are seated on the shared owned loops: an accept with nothing
 * queued waits on the listener's seat, and every read and write of an accepted connection runs on its [TcpSeat][
 * com.ditchoom.tcp.internal.seat.TcpSeat], so no thread is parked in `accept()` or in a read. It is what
 * `PlatformTcpListener.allocate` returns on the JVM and Android. Binds through `socket().bind(…)` because
 * `ServerSocketChannel.bind(…)` needs API 24.
 */
@OptIn(InternalSocketApi::class)
class SelectorTcpListener(
    private val config: TcpConfig = TcpConfig.Default,
) : PlatformTcpListener,
    TlsTerminatingServer {
    /** The wait after an accept the system refused for a shortage. */
    private val acceptPause = AcceptPause(config.clocks)

    private fun acceptFailedFact(e: Throwable): AcceptFailed =
        AcceptFailed(
            NO_REMOTE_PORT,
            acceptEnd(wrapJvmException(e, WhileDialing.Not(SocketOperation.Accept))),
            Where.Server(port().number),
        )

    private sealed interface Listener {
        data object Unbound : Listener

        /** A listening [channel] whose accepts wait on [seat]. */
        class Bound(
            val channel: ServerSocketChannel,
            val seat: ReadinessSeat,
        ) : Listener {
            /** The seat is closed once, whichever of close() and a cancelled collector comes first. */
            val closing = AtomicReference(Closing.Open)
        }
    }

    private enum class Closing { Open, Closed }

    private val listener = AtomicReference<Listener>(Listener.Unbound)

    override fun port(): Port =
        when (val l = listener.get()) {
            Listener.Unbound -> throw TcpException(TcpFailure.ListenerNotBound)
            is Listener.Bound -> Port(l.channel.socket().localPort)
        }

    override fun isListening() =
        when (val l = listener.get()) {
            Listener.Unbound -> false
            is Listener.Bound -> l.channel.isOpen
        }

    override suspend fun bind(
        at: BindTo,
        backlog: Backlog,
    ): Flow<TcpConnection> {
        val queued =
            when (backlog) {
                // The JDK's own default (0) is a queue of 50. Past the queue Windows refuses a client and macOS resets it at once; only
                // Linux lets it wait: a burst of clients met a refusal. The largest the system will give (it clamps: macOS 128, Windows
                // 200, Linux somaxconn), as the Linux native listener's SOMAXCONN.
                Backlog.OsDefault -> MAX_BACKLOG
                is Backlog.AtMost -> backlog.connections
            }
        admitFirstOpen(WhileDialing.Binding(at.port))
        val tls = config.serverTls?.let { withContext(Dispatchers.IO) { TlsServerContexts.of(it) } }
        // A host names the address; none is every address, as on every platform. An unnamed port on every address is an
        // ephemeral port that IPv4 loopback clients actually reach (see bindEphemeralServerChannel).
        val server =
            heldUntilReturned<ServerSocketChannel, ServerSocketChannel>({ it.closeQuietly() }) { hold ->
                withContext(Dispatchers.IO) {
                    // Before the listener exists: an accept may be refused for a full descriptor table, and mapping that must load nothing.
                    prepareFailureMapping()
                    val channel =
                        try {
                            if (at.isEphemeralWildcard()) bindEphemeralServerChannel(queued) else bindNamed(at, queued)
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: Throwable) {
                            throw wrapJvmException(e, WhileDialing.Binding(at.port))
                        }
                    try {
                        channel.configureBlocking(false)
                        channel.also(hold)
                    } catch (e: Throwable) {
                        channel.closeQuietly()
                        throw wrapJvmException(e, WhileDialing.Binding(at.port))
                    }
                }
            }
        // A loop that dies under the listener closes it, which ends the flow.
        val bound = Listener.Bound(server, ReadinessSeat(server, ChannelLoopGroup.shared.next()) { server.closeQuietly() })
        listener.set(bound)
        return when (tls) {
            null -> flow { acceptEach(bound) { channel -> handOverOrRefuse(channel)?.let { handOff(it) } } }
            else -> handshaken(bound, tls)
        }
    }

    /**
     * Accepted connections as they finish their handshakes: each runs its own on its own coroutine, so one slow or hostile
     * client holds up nobody, and a failed one is closed and reported ([HandshakeRefused]) while the listener goes on. At
     * most [MAX_PENDING_HANDSHAKES] are in flight; a connection past that is closed unanswered.
     */
    private fun handshaken(
        bound: Listener.Bound,
        tls: JvmServerTls,
    ): Flow<TcpConnection> =
        handshakenFlow<AcceptedChannel>(
            maxPending = MAX_PENDING_HANDSHAKES,
            timeout = config.connectTimeout,
            clock = config.clocks.monotonic,
            acceptEach = { deliver -> acceptEach(bound) { channel -> deliver(AcceptedChannel(channel, remotePortOf(channel))) } },
            closeRaw = { it.channel.closeQuietly() },
            handshake = { accepted ->
                // Owns the channel from here: any failure, a cancellation included, closes the socket made of it, or the channel.
                val socket =
                    try {
                        offTheAndroidMainThread(onAbandoned = { accepted.channel.closeQuietly() }) {
                            SeatAcceptedTcpConnection(accepted.channel, config.forAccepted())
                        }
                    } catch (t: Throwable) {
                        accepted.channel.closeQuietly()
                        throw t
                    }
                try {
                    socket.acceptTls(tls, config.connectTimeout)
                    socket
                } catch (t: Throwable) {
                    withContext(NonCancellable) { socket.close() }
                    throw t
                }
            },
            refused = {
                accepted,
                failure,
                ->
                config.watch.tell { HandshakeRefused(accepted.remotePort, failure, Where.Server(port().number)) }
            },
        )

    /** An accepted channel and the peer's port, read before anything can close it. */
    private class AcceptedChannel(
        val channel: SocketChannel,
        val remotePort: Int,
    )

    private fun remotePortOf(channel: SocketChannel): Int = (channel.socket().remoteSocketAddress as? InetSocketAddress)?.port ?: -1

    /** Accepts until the listener closes or the collector is cancelled, giving each connection's channel to [deliver]. */
    private suspend fun acceptEach(
        bound: Listener.Bound,
        deliver: suspend (SocketChannel) -> Unit,
    ) {
        val loop =
            AcceptLoop(
                pause = acceptPause,
                told = { e -> config.watch.tell { acceptFailedFact(e) } },
                endedBy = { e -> config.watch.tell { acceptFailedFact(e) } },
                // A cancelled collector closes the listener; its key is dropped too, or the port stays open.
                closeBound = { withContext(NonCancellable) { closeBound(bound) } },
            )
        loop.run(
            isListening = ::isListening,
            accept = { acceptOrWait(bound) },
            deliver = deliver,
        )
    }

    private suspend fun acceptOrWait(bound: Listener.Bound): Found<SocketChannel> {
        val server = bound.channel
        val accepted =
            offTheAndroidMainThread(onAbandoned = { if (it is Found.Connection) it.connection.closeQuietly() }) {
                server.accept()?.let { Found.Connection(it) } ?: Found.NoneQueued
            }
        when (accepted) {
            Found.NoneQueued ->
                when (bound.seat.awaitIncoming()) {
                    Readiness.Ready -> Unit
                    Readiness.Closed -> throw TransportException(ClosedFault.ClosedDuring(SocketOperation.Accept))
                }
            is Found.Connection -> Unit
        }
        return accepted
    }

    /** [handOver], except that a failure of this one connection ends it alone (see [preparingAccepted]): null, the channel closed. */
    private suspend fun handOverOrRefuse(channel: SocketChannel): TcpConnection? =
        config.preparingAccepted(remotePortOf(channel), {
            port().number
        }, typed = { wrapJvmException(it, WhileDialing.Not(SocketOperation.Accept)) }) { handOver(channel) }

    /** Seats the accepted channel on a shared loop; a connection that cannot reach the collector is closed. */
    private suspend fun handOver(channel: SocketChannel): TcpConnection =
        try {
            currentCoroutineContext().ensureActive()
            offTheAndroidMainThread(onAbandoned = { channel.closeQuietly() }) { SeatAcceptedTcpConnection(channel, config.forAccepted()) }
        } catch (t: Throwable) {
            channel.closeQuietly()
            throw t
        }

    override suspend fun close() {
        when (val l = listener.get()) {
            Listener.Unbound -> Unit
            is Listener.Bound -> closeBound(l)
        }
    }

    /** Waits end, the loop lets go of the listener's key, and the channel closes. Idempotent. */
    private suspend fun closeBound(bound: Listener.Bound) {
        if (bound.closing.compareAndSet(Closing.Open, Closing.Closed)) bound.seat.close()
        offTheAndroidMainThread { bound.channel.aClose() }
        // The channel is closed: the loop is told to drop its key (see ReadinessSeat.channelClosed).
        bound.seat.channelClosed()
    }

    private companion object {
        /** Handshakes a server runs at once; a connection past it is closed before it is read. */
        const val MAX_PENDING_HANDSHAKES = 1024
    }

    /** Every address, on a port the system picks: the one bind that proves IPv4 loopback reaches what it drew. */
    private fun BindTo.isEphemeralWildcard(): Boolean {
        val where = address
        return port == LocalPort.Ephemeral && where is BindAddress.AnyAddress && where.stack != Stack.V4Only
    }

    private fun bindNamed(
        at: BindTo,
        backlog: Int,
    ): ServerSocketChannel {
        // The JDK sets SO_REUSEADDR on a listener, so that a restarted server is not kept off its port by TIME_WAIT. On
        // Darwin that also lets a wildcard and a specific address share a port; see requirePortNotHeldElsewhere.
        val local = at.toInetSocketAddress()
        if (local.port > 0) requirePortNotHeldElsewhere(local.port)
        val channel = ServerSocketChannel.open()
        try {
            channel.socket().bind(local, backlog)
            return channel
        } catch (e: Throwable) {
            channel.closeQuietly()
            if (e is IOException) refuseMissingZone(local, e)
            throw e
        }
    }

    /**
     * A bind to a zone number no interface has: EINVAL on macOS, ENODEV on Linux, EADDRNOTAVAIL on Windows. EINVAL has other reasons too,
     * so the system is asked for the interface instead of the errno being read.
     */
    private fun refuseMissingZone(
        local: InetSocketAddress,
        refused: IOException,
    ) {
        val address = local.address
        if (address is Inet6Address && address.scopeId != 0 && NetworkInterface.getByIndex(address.scopeId) == null) {
            throw TransportException(
                TransportFailure.Listen.AddressNotLocal(PlatformDetail.Text("no interface ${address.scopeId}")),
                refused,
            )
        }
    }

    private fun SocketChannel.closeQuietly() {
        try {
            close()
        } catch (_: Throwable) {
        }
    }

    private fun ServerSocketChannel.closeQuietly() {
        try {
            close()
        } catch (_: Throwable) {
        }
    }
}

/** The peer's port of a connection that was dropped before accept could read its address. */
private const val NO_REMOTE_PORT = 0

/** What `listen` is asked for when the caller has no number: the system clamps it to its own largest queue. */
private const val MAX_BACKLOG = 65535
