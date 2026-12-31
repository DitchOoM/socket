@file:OptIn(ExperimentalSansIoApi::class, InternalSocketApi::class)
@file:MustUseReturnValues

package com.ditchoom.tcp

import com.ditchoom.address.Dial
import com.ditchoom.address.Dialed
import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.ByteCount
import com.ditchoom.buffer.WriteBuffer
import com.ditchoom.io.ByteLink
import com.ditchoom.io.Deadline
import com.ditchoom.io.LetGo
import com.ditchoom.io.LinkReads
import com.ditchoom.io.LinkWrites
import com.ditchoom.io.Portion
import com.ditchoom.io.ReadRoom
import com.ditchoom.io.ReadRoomOf
import com.ditchoom.io.TakeOnce
import com.ditchoom.io.dialUnlessAbandoned
import com.ditchoom.io.drive
import com.ditchoom.io.read
import com.ditchoom.io.write
import com.ditchoom.outcome.End
import com.ditchoom.outcome.EndCode
import com.ditchoom.outcome.Failure
import com.ditchoom.outcome.HalfCloseNotOnTheWire
import com.ditchoom.outcome.Outcome
import com.ditchoom.outcome.getOrElse
import com.ditchoom.sansio.Clock
import com.ditchoom.sansio.Driven
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.InternalSansIoApi
import com.ditchoom.sansio.Limits
import com.ditchoom.sansio.LinkInfo
import com.ditchoom.sansio.LinkTurn
import com.ditchoom.sansio.Nanos
import com.ditchoom.sansio.Redial
import com.ditchoom.sansio.Transport
import com.ditchoom.sansio.Watch
import com.ditchoom.sansio.asEnd
import com.ditchoom.sansio.call.Interceptors
import com.ditchoom.sansio.call.ReplaySafety
import com.ditchoom.tcp.sansio.onOnePumpThread
import com.ditchoom.transport.DialOpen
import com.ditchoom.transport.InternalSocketApi
import com.ditchoom.transport.NotOpened
import com.ditchoom.transport.OpenCall
import com.ditchoom.transport.OpenKind
import com.ditchoom.transport.OpenTarget
import com.ditchoom.transport.Pumped
import com.ditchoom.transport.SocketReads
import com.ditchoom.transport.TransportConfig
import com.ditchoom.transport.Untrusted
import com.ditchoom.transport.dialEnd
import com.ditchoom.transport.linkEnd
import com.ditchoom.transport.tls.Tls
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher

/**
 * A sans-io [Transport] over this platform's client socket: every [Transport.run] dials [host]:[port] with [config] (TLS
 * when [tls] is a [TlsConfig]) and pumps the session over the connection until it ends. TCP and TLS on every
 * platform (JVM and Android NIO, Apple Network.framework, Node `net`, Linux io_uring).
 *
 * ```kotlin skip="the machines are the protocol's own"
 * val session = Session(LineMachines(), Limits.Default, Reconnect.with(Reconnect.Exponential))
 * val closed = session.runOn(TcpConnection.transport(Dial("example.com", 7000), TransportConfig.Default, tls = TlsConfig.Default))
 * ```
 *
 * While the session waits to dial again, the transport waits on [TransportConfig.redialHints]: the plan's backoff alone by
 * default; `transport`'s `TransportConfig.withNetworkMonitor()` dials at once when the network returns or changes.
 *
 * Reads never time out (`config.readPolicy` is not used: a session's machine owns its deadlines). A dial that fails
 * answers [NotOpened] or [Untrusted]; a connection lost answers `End.Lost`; the peer's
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
        socket.tellsWhenOutlived(session)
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
): Outcome<TcpConnection, NotOpened> {
    val chain = config.transport.interceptorChain
    return if (chain === Interceptors.None) {
        dialSocket(to, config, reach)
    } else {
        object : DialOpen<TcpConnection>(config.transport.releases) {
            override suspend fun open() = dialSocket(to, config, reach)

            override suspend fun release(value: TcpConnection) = value.close()
        }.through(chain, OpenCall(OpenKind.Dial, OpenTarget.Dialing(to), ReplaySafety.Safe))
    }
}

private suspend fun dialSocket(
    to: Dial,
    config: TcpConfig,
    reach: Reach,
): Outcome<TcpConnection, NotOpened> = config.dialed(reach, to) { dialEnd(it, Dialed.Target(to)) }

/**
 * What [dialAhead] made: the open connection's [tls] (what ALPN agreed), and the [transport] whose first run pumps a session over it.
 *
 * The connection is this object's until a run takes it, and that run's from then on (it closes it when its link ends). A session
 * that ends without a run (closed or cancelled before its first dial) took nothing: whoever was given this calls [DialledAhead.drop] once that
 * session is over, and the connection is closed then, by exactly one of the two.
 */
@ExperimentalSansIoApi
@InternalSocketApi
class DialledAhead internal constructor(
    val tls: Tls,
    private val socket: TcpConnection,
    private val config: TransportConfig,
    private val to: Dial,
) : TakeOnce<TcpConnection>(socket) {
    val transport: Transport = AheadTransport(socket, this, tls, config, to)

    /** [transport] holding at most [bytes] read and not released ([TransportConfig.heldBytes]): the protocol the server picked may want its own bound. */
    fun transportHolding(bytes: ByteCount): Transport = AheadTransport(socket, this, tls, config.withHeldBytes(bytes), to)

    /**
     * Closes the connection unless a run took it: when no session is to run on it, and after the session that was to (it may have
     * ended before its first run). Does nothing for a connection a run took, which that run closes. A cancelled caller closes it too.
     */
    override suspend fun onAbandoned(value: TcpConnection) = value.close()

    override fun toString(): String = "DialledAhead($tls)"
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
): Outcome<DialledAhead, NotOpened> {
    val tcp = TcpConfig.client(disclosedThrough(reach, config), tls, options)
    val socket = dialThrough(to, tcp, reach).getOrElse { return Outcome.failed(it) }
    return Outcome.ok(DialledAhead(socket.tls, socket, tcp.transport, to))
}

/** The one link of a connection dialled before its session: the same pump and the same facts as [SocketTransport]'s. */
private class AheadTransport(
    private val socket: TcpConnection,
    private val once: TakeOnce<TcpConnection>,
    private val tls: Tls,
    private val config: TransportConfig,
    private val to: Dial,
) : Transport {
    /** The pump of a session with no link turn of ours, made without touching the connection: it runs once, as an accepted one's. */
    private val pump = socket.transport(config)

    override val clock: Clock get() = config.clocks.monotonic

    override val memory: BufferFactory get() = config.bufferFactory

    override suspend fun run(session: Driven): Failure {
        // Dropped before any run: the session it was dialled for was over already. A later run finds the connection as the first left it,
        // so what is taken here is only the right to run it: the socket stays this transport's for the runs after.
        once.take(got = { }, before = { }, dropped = { return End.WeFinished })
        socket.tellsWhenOutlived(session)
        val turn = session.turn
        if (turn !is SocketLinkTurn) return pump.run(session)
        turn.negotiated(tls)
        return onOnePumpThread {
            drive(ByteStreamLink(socket, turn), session, clock, config.sessionLimits(), config.io.readBufferSize, memory)
        }
    }

    override fun link(session: Driven): LinkTurn = SocketLinkTurn.of(this, config.watch, config.clocks, "tcp", session)

    override fun watch(): Watch = config.watch

    override fun toString(): String = "AheadTransport($to)"
}

/** Whoever watches what the links of [session] move hears when this connection is to begin nothing new, and its observer why. */
@OptIn(InternalSansIoApi::class)
private fun TcpConnection.tellsWhenOutlived(session: Driven) {
    val reads = scopedReads
    if (reads !is SocketReads) return
    val turn = session.turn
    reads.whenBesideVpn { network, vpn ->
        if (turn is SocketLinkTurn) turn.besideVpn(network, vpn)
        session.moves.outlived()
    }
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
                to.ended(why.asEnd())
            }
        })
    }

    override suspend fun write(
        portion: Portion,
        to: LinkWrites,
    ) {
        val size = portion.size.toLong()
        val sent =
            try {
                stream.scopedSends.write(portion, written = { Outcome.Ok }, failed = { Outcome.failed(it) })
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                Outcome.failed(linkEnd(e))
            }
        sent.fold({
            counts.sent(size)
            to.written()
        }, { why -> to.ended(why.asEnd()) })
    }

    /** Every engine goes on from a copy: its own, or one made between two of its reads of the memory. */
    override suspend fun letGo(portion: Portion): LetGo {
        stream.scopedSends.letGo(portion)
        return LetGo.Now
    }

    /**
     * Ends our direction (a FIN; close_notify first under TLS) while reads go on. Network.framework under TLS cannot
     * ([HalfCloseNotOnTheWire]): nothing is sent there, and our direction ends when the whole link does.
     */
    override suspend fun finish(to: LinkWrites) {
        stream.closeWrite().fold({
            counts.halfClosed()
            to.written()
        }, { why -> if (why === HalfCloseNotOnTheWire) to.written() else to.ended(why.asEnd()) })
    }

    /** TCP cannot tell the peer to stop sending: what arrives after is read and dropped. */
    override fun stop(code: EndCode) = Unit

    /** TCP carries no code: the connection is reset (what is unsent is dropped, the socket freed at once), not ended with a FIN. */
    override suspend fun abort(code: EndCode) = stream.abort()

    /** Ends a read in flight. */
    override suspend fun close() = stream.close()
}
