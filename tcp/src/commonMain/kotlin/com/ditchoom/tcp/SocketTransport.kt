@file:OptIn(ExperimentalSansIoApi::class, InternalSocketApi::class)

package com.ditchoom.tcp

import com.ditchoom.address.Dial
import com.ditchoom.address.Dialed
import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.ByteCount
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.WriteBuffer
import com.ditchoom.io.ByteLink
import com.ditchoom.io.Deadline
import com.ditchoom.io.LinkReads
import com.ditchoom.io.LinkWrites
import com.ditchoom.io.ReadRoom
import com.ditchoom.io.ReadRoomOf
import com.ditchoom.io.dialUnlessAbandoned
import com.ditchoom.io.drive
import com.ditchoom.io.read
import com.ditchoom.outcome.End
import com.ditchoom.outcome.EndCode
import com.ditchoom.outcome.Failure
import com.ditchoom.outcome.Outcome
import com.ditchoom.outcome.getOrElse
import com.ditchoom.sansio.Clock
import com.ditchoom.sansio.Driven
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.Limits
import com.ditchoom.sansio.LinkInfo
import com.ditchoom.sansio.LinkTurn
import com.ditchoom.sansio.Nanos
import com.ditchoom.sansio.Redial
import com.ditchoom.sansio.Transport
import com.ditchoom.sansio.Watch
import com.ditchoom.sansio.call.Interceptors
import com.ditchoom.sansio.call.ReplaySafety
import com.ditchoom.tcp.sansio.onOnePumpThread
import com.ditchoom.transport.DialOpen
import com.ditchoom.transport.InternalSocketApi
import com.ditchoom.transport.OpenCall
import com.ditchoom.transport.OpenKind
import com.ditchoom.transport.OpenTarget
import com.ditchoom.transport.Pumped
import com.ditchoom.transport.TransportConfig
import com.ditchoom.transport.Unreachable
import com.ditchoom.transport.Untrusted
import com.ditchoom.transport.dialEnd
import com.ditchoom.transport.linkEnd
import com.ditchoom.transport.tls.Tls
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.time.Duration

/**
 * A sans-io [Transport] over this platform's client socket: every [Transport.run] dials [host]:[port] with [config] (TLS
 * when [tls] is a [TlsConfig]) and pumps the session over the connection until it ends. TCP and TLS on every
 * platform (JVM and Android NIO, Apple Network.framework, Node `net`, Linux io_uring).
 *
 * ```
 * val session = Session(LineMachines(), Limits.Default, Reconnect.with(Reconnect.Exponential))
 * val closed = session.runOn(TcpConnection.transport(Dial("example.com", 7000), TransportConfig.Default, tls = TlsConfig.Default))
 * ```
 *
 * While the session waits to dial again, the transport waits on [TransportConfig.redialHints]: the plan's backoff alone by
 * default; `transport`'s `TransportConfig.withNetworkMonitor()` dials at once when the network returns or changes.
 *
 * Reads never time out (`config.readPolicy` is not used: a session's machine owns its deadlines). A dial that fails
 * answers [Unreachable] or [Untrusted]; a connection lost answers `End.Lost`; the peer's
 * reset `End.PeerReset`; our own code throwing, `End.Threw`. The link's codes are [Unit]: TCP carries none.
 */
@ExperimentalSansIoApi
fun TcpConnection.Companion.transport(
    to: Dial,
    config: TransportConfig,
    tls: ClientTls = ClientTls.Plaintext,
    options: TcpOptions = TcpOptions.Default,
): Transport = transport(to, config, tls, options, Reach.Os)

/** [transport] with its sockets from [reach]: the operating system's, or a test's network. */
@ExperimentalSansIoApi
@InternalSocketApi
fun TcpConnection.Companion.transport(
    to: Dial,
    config: TransportConfig,
    tls: ClientTls,
    options: TcpOptions,
    reach: Reach,
): Transport = SocketTransport(to, TcpConfig.client(disclosedThrough(reach, config), tls, options), reach)

private class SocketTransport(
    private val to: Dial,
    private val tcp: TcpConfig,
    private val reach: Reach,
) : Transport,
    Pumped {
    private val config: TransportConfig get() = tcp.transport

    /** A test's network gives its own dispatcher; the operating system's sockets leave a client its own. */
    override fun pumpedOn(own: CoroutineDispatcher): CoroutineDispatcher =
        when (reach) {
            Reach.Os -> own
            is Reach.Through ->
                when (val time = reach.network.time()) {
                    NetworkTime.Process -> own
                    is NetworkTime.Simulated -> time.dispatcher
                }
        }

    override val clock: Clock get() = config.clocks.monotonic

    /** The memory the socket reads into and writes from: [TransportConfig.bufferFactory]. */
    override val memory: BufferFactory get() = config.bufferFactory

    override suspend fun run(session: Driven): Failure {
        val turn = session.turn
        // This dial's own place at the config's memory when somebody observes Buffers: told right after the link's end.
        val memory = if (turn is SocketLinkTurn) turn.seated(config.bufferFactory) else config.bufferFactory
        val dialConfig = if (memory === config.bufferFactory) tcp else tcp.withBufferFactory(memory)
        val dialed = session.dialUnlessAbandoned(Outcome.failed(End.WeFinished)) { dialThrough(to, dialConfig, reach) }
        val socket = dialed.getOrElse { return it }
        val counts =
            if (turn is SocketLinkTurn) {
                turn.negotiated(socket.tls)
                turn
            } else {
                LinkCounts.Off
            }
        return onOnePumpThread {
            drive(
                ByteStreamLink(socket, counts),
                session,
                clock,
                config.sessionLimits(),
                config.io.readBufferSize,
                memory,
            )
        }
    }

    override fun link(session: Driven): LinkTurn = SocketLinkTurn.of(this, config.watch, config.clocks, "tcp", session)

    override fun watch(): Watch = config.watch

    override suspend fun idle(
        until: Nanos,
        redial: Redial,
    ) = config.redialHints.idle(clock, until, redial, config.watch)

    override fun toString(): String = "SocketTransport($to)"
}

/** One dial of [to] through the config's interceptors: a socket opened, or why not. A cancellation is thrown. */
private suspend fun dialThrough(
    to: Dial,
    config: TcpConfig,
    reach: Reach,
): Outcome<TcpConnection> {
    val chain = config.transport.interceptorChain
    return if (chain === Interceptors.None) {
        dialSocket(to, config, reach)
    } else {
        DialOpen { dialSocket(to, config, reach) }.through(chain, OpenCall(OpenKind.Dial, OpenTarget.Dialing(to), ReplaySafety.Safe))
    }
}

private suspend fun dialSocket(
    to: Dial,
    config: TcpConfig,
    reach: Reach,
): Outcome<TcpConnection> {
    val socket = config.allocateClient(reach)
    try {
        socket.open(to)
    } catch (e: CancellationException) {
        socket.close()
        throw e
    } catch (e: Throwable) {
        socket.close()
        return Outcome.failed(dialEnd(e, Dialed.Target(to)))
    }
    return Outcome.ok(socket)
}

/**
 * What [dialAhead] made: the open connection's [tls] (what ALPN agreed), and the [transport] whose first run pumps a session over it.
 *
 * The connection is this object's until a run takes it, and that run's from then on (it closes it when its link ends). A session
 * that ends without a run (closed or cancelled before its first dial) took nothing: whoever was given this calls [drop] once that
 * session is over, and the connection is closed then, by exactly one of the two.
 */
@ExperimentalSansIoApi
@InternalSocketApi
class DialledAhead internal constructor(
    val tls: Tls,
    socket: TcpConnection,
    private val config: TransportConfig,
    private val to: Dial,
) {
    private val hold = AheadHold(socket)

    val transport: Transport = AheadTransport(hold, tls, config, to)

    /** [transport] holding at most [bytes] read and not released ([TransportConfig.heldBytes]): the protocol the server picked may want its own bound. */
    fun transportHolding(bytes: ByteCount): Transport = AheadTransport(hold, tls, config.withHeldBytes(bytes), to)

    /**
     * Closes the connection unless a run took it: when no session is to run on it, and after the session that was to (it may have
     * ended before its first run). Does nothing for a connection a run took, which that run closes. A cancelled caller closes it too.
     */
    suspend fun drop() = hold.drop()

    override fun toString(): String = "DialledAhead($tls)"
}

/** Who has a connection dialled ahead: nobody yet, the run that took it, or nobody any more (dropped, and closed). */
@OptIn(ExperimentalAtomicApi::class)
private class AheadHold(
    private val socket: TcpConnection,
) {
    sealed interface Held

    /** Open, and no run has taken it: a [drop] closes it. */
    class Unrun(
        val socket: TcpConnection,
    ) : Held

    /** What a run finds: the connection, or that it was dropped. */
    sealed interface Taken : Held

    /** A run took it and closes it; a later run finds it as that one left it. */
    class Run(
        val socket: TcpConnection,
    ) : Taken

    /** Closed with no run: a run that comes now has no link. */
    data object Dropped : Taken

    private val held = AtomicReference<Held>(Unrun(socket))

    /** The pump of a session with no link turn of ours, made without touching the connection: it runs once, as an accepted one's. */
    fun once(config: TransportConfig): Transport = socket.transport(config)

    /** For a run: the connection (taken now, or by an earlier run), or that it was dropped. */
    fun take(): Taken {
        while (true) {
            when (val now = held.load()) {
                is Taken -> return now
                is Unrun -> Run(now.socket).let { if (held.compareAndSet(now, it)) return it }
            }
        }
    }

    /** Closes it unless a run took it, whatever became of the caller: a pump that was cancelled drops what it never ran on. */
    suspend fun drop() {
        val now = held.load()
        if (now is Unrun && held.compareAndSet(now, Dropped)) withContext(NonCancellable) { now.socket.close() }
    }
}

/**
 * Dials [to] now, before there is a session: for a client whose protocol is what the server picks (ALPN), so the machine is chosen after the
 * handshake and before the first byte. The transport it answers runs one session, on this connection.
 */
@ExperimentalSansIoApi
@InternalSocketApi
suspend fun TcpConnection.Companion.dialAhead(
    to: Dial,
    config: TransportConfig,
    tls: ClientTls,
    options: TcpOptions,
    reach: Reach,
): Outcome<DialledAhead> {
    val tcp = TcpConfig.client(disclosedThrough(reach, config), tls, options)
    val socket = dialThrough(to, tcp, reach).getOrElse { return Outcome.failed(it) }
    return Outcome.ok(DialledAhead(socket.tls, socket, tcp.transport, to))
}

/** The one link of a connection dialled before its session: the same pump and the same facts as [SocketTransport]'s. */
private class AheadTransport(
    private val hold: AheadHold,
    private val tls: Tls,
    private val config: TransportConfig,
    private val to: Dial,
) : Transport {
    private val once = hold.once(config)

    override val clock: Clock get() = config.clocks.monotonic

    override val memory: BufferFactory get() = config.bufferFactory

    override suspend fun run(session: Driven): Failure {
        val socket =
            when (val held = hold.take()) {
                is AheadHold.Run -> held.socket
                // Dropped before any run: the session it was dialled for was over already.
                AheadHold.Dropped -> return End.WeFinished
            }
        val turn = session.turn
        if (turn !is SocketLinkTurn) return once.run(session)
        turn.negotiated(tls)
        return onOnePumpThread {
            drive(ByteStreamLink(socket, turn), session, clock, config.sessionLimits(), config.io.readBufferSize, memory)
        }
    }

    override fun link(session: Driven): LinkTurn = SocketLinkTurn.of(this, config.watch, config.clocks, "tcp", session)

    override fun watch(): Watch = config.watch

    override fun toString(): String = "AheadTransport($to)"
}

/** The session bounds a socket's pump keeps: the defaults, holding at most [TransportConfig.heldBytes] read. */
@ExperimentalSansIoApi
internal fun TransportConfig.sessionLimits(): Limits = Limits.Default.withMaxHeldBytes(heldBytes)

/**
 * A [ByteLink] over a [TcpConnection]: each read is a scoped one, its lent bytes copied into the pump's chunk; what does
 * not fit stays the socket's, for the next read (its held bytes), so nothing here holds a buffer between reads.
 */
internal class ByteStreamLink(
    private val stream: TcpConnection,
    private val counts: LinkCounts = LinkCounts.Off,
) : ByteLink {
    override val info: LinkInfo get() = LinkInfo.ByteStream

    override val readsWithoutBuffer: Boolean get() = true

    override suspend fun read(
        into: WriteBuffer,
        to: LinkReads,
    ) = read(ReadRoomOf(into), to)

    override suspend fun read(
        room: ReadRoom,
        to: LinkReads,
    ) {
        val copied =
            try {
                stream.read(Deadline.UntilClosed) { readInto(room.take()) }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                return to.ended(linkEnd(e))
            }
        copied.fold({
            counts.received(it.toLong())
            to.bytes(it)
        }, { why ->
            if (why ===
                End.PeerFinished
            ) {
                to.finished()
            } else {
                to.ended(endOf(why))
            }
        })
    }

    override suspend fun write(
        segments: List<ReadBuffer>,
        to: LinkWrites,
    ) {
        val size = if (counts === LinkCounts.Off) 0L else segments.sumOf { it.remaining().toLong() }
        try {
            stream.writeGathered(segments, Duration.INFINITE)
            counts.sent(size)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            return to.ended(linkEnd(e))
        }
        to.written()
    }

    /**
     * Ends our direction (a FIN; close_notify first under TLS) while reads go on. Network.framework under TLS cannot
     * ([HalfCloseNotOnTheWire]): nothing is sent there, and our direction ends when the whole link does.
     */
    override suspend fun finish(to: LinkWrites) {
        stream.closeWrite().fold({
            counts.halfClosed()
            to.written()
        }, { why -> if (why === HalfCloseNotOnTheWire) to.written() else to.ended(endOf(why)) })
    }

    /** TCP cannot tell the peer to stop sending: what arrives after is read and dropped. */
    override fun stop(code: EndCode) = Unit

    /** TCP carries no code: the connection is reset (what is unsent is dropped, the socket freed at once), not ended with a FIN. */
    override suspend fun abort(code: EndCode) = stream.abort()

    /** Ends a read in flight. */
    override suspend fun close() = stream.close()
}

/** The [End] a scoped read's [failure] is: with no deadline it is always one. */
private fun endOf(failure: Failure): End = failure as? End ?: End.Threw(IllegalStateException("a read with no deadline failed: $failure"))
