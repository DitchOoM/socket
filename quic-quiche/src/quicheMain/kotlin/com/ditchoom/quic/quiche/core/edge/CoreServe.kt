@file:OptIn(ExperimentalAtomicApi::class)

package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.io.Clocks
import com.ditchoom.io.Deadline
import com.ditchoom.io.datagram.PeerKey
import com.ditchoom.io.heldUntilReturned
import com.ditchoom.io.loop.LoopPort
import com.ditchoom.io.loop.Published
import com.ditchoom.quic.QuicServerOptions
import com.ditchoom.quic.QuicTlsConfig
import com.ditchoom.quic.ServeWatch
import com.ditchoom.quic.WaitEnd
import com.ditchoom.quic.quiche.QuicRole
import com.ditchoom.quic.quiche.QuicheApi
import com.ditchoom.quic.quiche.core.conn.Ledgers
import com.ditchoom.quic.quiche.core.conn.MismatchResponse
import com.ditchoom.quic.quiche.core.demux.Demux
import com.ditchoom.quic.quiche.core.demux.ServerConfig
import com.ditchoom.quic.quiche.core.life.ConnEnd
import com.ditchoom.quic.quiche.core.loop.Loop
import com.ditchoom.quic.quiche.core.loop.LoopStart
import com.ditchoom.quic.quiche.core.loop.platformLinks
import com.ditchoom.quic.quiche.core.loop.startLoop
import com.ditchoom.quic.quiche.core.observe.ServerCounts
import com.ditchoom.quic.quiche.core.ready.NetStack
import com.ditchoom.quic.quiche.core.sched.HandlerPool
import com.ditchoom.quic.quiche.core.sched.LoopWork
import com.ditchoom.quic.quiche.core.sched.SendRule
import com.ditchoom.quic.quiche.core.sched.sendRuleOfThisRuntime
import com.ditchoom.quic.quiche.core.time.LoopClock
import com.ditchoom.quic.quiche.core.udp.EndpointLinks
import com.ditchoom.quic.quiche.core.udp.SocketBuffers
import com.ditchoom.quic.quiche.core.udp.SocketReport
import com.ditchoom.quic.quiche.core.udp.listForFailures
import com.ditchoom.quic.quiche.link.NativeLinks
import com.ditchoom.quic.tuning.UdpBatching
import com.ditchoom.sansio.Clock
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.withContext
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi

/** Who runs a server's [Loop]. */
internal enum class LoopDriver {
    /** A dedicated platform thread, started with the server. */
    OwnThread,

    /** The caller, which makes every pass itself on a clock of its own: a server on virtual time, for tests. */
    Caller,
}

/**
 * A server on the run-to-completion core: one loop thread over one unconnected socket, serving every connection it
 * accepted. An established connection is offered through [accept] and [next] as the same [CoreConnection] a
 * client uses, so streams, callers in place, typed exceptions and failure tiers behave alike on both sides.
 */
@Published
internal class CoreServer(
    /** The port the socket is bound to. */
    val port: Int,
    val loop: Loop,
    val parts: Demux,
    val counts: ServerCounts,
    private val accepted: AcceptLine<CoreConnection>,
    /** The socket's granted buffer sizes, and its drop count on demand. */
    val socket: SocketReport,
    private val stopped: CompletableDeferred<Unit>,
    /** The threads its connections' application code runs on. */
    val handlers: HandlerPool,
    /** Whose socket the server reads: its close waits until a lent one is free again. */
    private val hold: ChannelHold = ChannelHold.Owned,
    /** What the close's wait for a lent channel is bounded on. */
    private val clocks: Clocks,
    /** What the server tallies: its socket and its connections. */
    val ledgers: Ledgers,
) {
    private val closing = CloseCell(ShutServer(parts, stopped))
    private val refusing = AtomicReference(false)
    private val refused = CompletableDeferred<Unit>()

    init {
        listForFailures(socket, QuicRole.Server)
    }

    /** The connections offered that no accept took yet. */
    val waiting: Int get() = accepted.waiting

    /**
     * The next connection the server offered, or [ServerNext.Stopped] once the server stopped. Each connection is offered from its own lane of
     * the server's pool, so connections come in an order that may differ from the one they were established in. A call that is cancelled takes
     * none: the connection is the next one's.
     */
    suspend fun next(): ServerNext = accepted.next(got = { ServerNext.Offered(it) }, over = { ServerNext.Stopped })

    /** The time an accept's wait is counted on. */
    val clock: Clock get() = clocks.monotonic

    /** [next], waiting until [until] at most, then [ServerNext.Late]: no connection is lost by it. */
    suspend fun next(until: WaitEnd): ServerNext =
        accepted.next(until, clock, got = { ServerNext.Offered(it) }, over = { ServerNext.Stopped }, late = { ServerNext.Late })

    /**
     * Takes no new connection: an Initial that would start one is dropped, and [next] answers what was offered
     * already, then the end. The connections the server has go on, and the port stays bound until [close]. Returns once the
     * loop has applied it, so an Initial that reaches the loop after this returns is dropped; one the loop took before may
     * have started a connection already.
     */
    suspend fun stopAccepting() {
        if (refusing.compareAndSet(false, true)) loop.port.submit(StopAdmitting(parts, refused))
        accepted.close()
        refused.await()
    }

    /**
     * Stops accepting, closes every connection with its CONNECTION_CLOSE sent, and returns once the loop has stopped and
     * closed its socket; a lent channel is free again by then, unless this answers that a thread is still inside it.
     */
    suspend fun close(): LetGo {
        closing.begin(loop.port)
        stopped.await()
        return hold.letGo(clocks)
    }
}

private enum class Closing { Not, Asked }

/** Whether a close was asked for: the first asker hands the loop its shutdown, later ones only wait. */
@Published
private class CloseCell(
    private val shut: LoopWork,
) {
    private val state = AtomicReference(Closing.Not)

    fun begin(port: LoopPort<LoopWork, ConnEnd>) {
        if (state.compareAndSet(Closing.Not, Closing.Asked)) port.submit(shut)
    }
}

/** Loop work: the server starts no new connection. */
private class StopAdmitting(
    private val demux: Demux,
    private val applied: CompletableDeferred<Unit>,
) : LoopWork() {
    override fun run(port: LoopPort<LoopWork, ConnEnd>) {
        demux.refuseNew()
        applied.complete(Unit)
    }

    // The loop had stopped first: nothing is admitted any more.
    override fun gone(end: ConnEnd) {
        applied.complete(Unit)
    }
}

/** Loop work: the server's owner closes it. */
private class ShutServer(
    private val demux: Demux,
    private val stopped: CompletableDeferred<Unit>,
) : LoopWork() {
    override fun run(port: LoopPort<LoopWork, ConnEnd>) = demux.beginShutdown()

    // The loop had already stopped and ended its connections with it.
    override fun gone(end: ConnEnd) {
        stopped.complete(Unit)
    }
}

/**
 * Binds [bind] and serves on it with the certificate of [tls]. Setup that touches files, sockets and native libraries
 * runs on the [setupLane], off the caller's thread. [wrapIo] may wrap the socket's batch interface, which a test uses
 * to see what the loop sends and receives.
 */
internal suspend fun coreServe(
    bind: PeerKey,
    tls: QuicTlsConfig,
    options: QuicServerOptions,
    factory: BufferFactory,
    api: QuicheApi,
    readPolicy: Deadline,
    writePolicy: Deadline,
    config: ServerConfig,
    wrapIo: (EndpointLinks) -> EndpointLinks = { it },
    buffers: SocketBuffers = SocketBuffers.Default,
    clock: LoopClock,
    driver: LoopDriver = LoopDriver.OwnThread,
    stack: NetStack,
    batching: UdpBatching = options.udpBatching,
    datagramSize: DatagramSize = DatagramSize.Probed,
    mismatch: MismatchResponse = MismatchResponse.Unpaced,
    sends: SendRule = sendRuleOfThisRuntime,
    starter: (Loop, String) -> LoopStart = ::startLoop,
    /** The ceiling of the interface an address is on: the host's table, which a test replaces with the link it builds. */
    pathCeiling: (PeerKey) -> PathCeiling = laneMtus::ceilingOf,
    /** The links a server's socket can be opened as: the platform's, which a test wraps to count what its sockets do. */
    links: (NetStack) -> NativeLinks = NetStack::platformLinks,
): CoreServer =
    coreServe(
        ServerPort.Bound(bind),
        tls,
        options,
        factory,
        api,
        readPolicy,
        writePolicy,
        config,
        wrapIo,
        buffers,
        clock,
        driver,
        stack,
        batching,
        datagramSize,
        mismatch,
        sends,
        starter,
        pathCeiling,
        links,
    )

/**
 * Serves on [channel], which the caller lent and keeps: the server reads and writes it, never closes it, and runs with
 * the options [onLentChannel] gives. [wrapIo] may wrap the channel's batch interface, as [coreServe]'s does.
 */
internal suspend fun coreServeLent(
    channel: LentChannel,
    tls: QuicTlsConfig,
    options: QuicServerOptions,
    factory: BufferFactory,
    api: QuicheApi,
    readPolicy: Deadline,
    writePolicy: Deadline,
    config: ServerConfig,
    wrapIo: (EndpointLinks) -> EndpointLinks = { it },
    clock: LoopClock,
    stack: NetStack,
): CoreServer =
    coreServe(
        ServerPort.Lent(channel),
        tls,
        options.onLentChannel(),
        factory,
        api,
        readPolicy,
        writePolicy,
        config,
        wrapIo,
        clock = clock,
        stack = stack,
    )

/** Serves on [link], which the caller gave and keeps: the server reads and writes it, never closes it. */
internal suspend fun coreServeGiven(
    link: GivenLink,
    tls: QuicTlsConfig,
    options: QuicServerOptions,
    factory: BufferFactory,
    api: QuicheApi,
    readPolicy: Deadline,
    writePolicy: Deadline,
    config: ServerConfig,
    clock: LoopClock,
    stack: NetStack,
): CoreServer =
    coreServe(
        ServerPort.Given(link),
        tls,
        options,
        factory,
        api,
        readPolicy,
        writePolicy,
        config,
        { it },
        clock = clock,
        stack = stack,
    )

private suspend fun coreServe(
    port: ServerPort,
    tls: QuicTlsConfig,
    options: QuicServerOptions,
    factory: BufferFactory,
    api: QuicheApi,
    readPolicy: Deadline,
    writePolicy: Deadline,
    config: ServerConfig,
    wrapIo: (EndpointLinks) -> EndpointLinks,
    buffers: SocketBuffers = SocketBuffers.Default,
    clock: LoopClock,
    driver: LoopDriver = LoopDriver.OwnThread,
    stack: NetStack,
    batching: UdpBatching = options.udpBatching,
    datagramSize: DatagramSize = DatagramSize.Probed,
    mismatch: MismatchResponse = MismatchResponse.Unpaced,
    sends: SendRule = sendRuleOfThisRuntime,
    starter: (Loop, String) -> LoopStart = ::startLoop,
    pathCeiling: (PeerKey) -> PathCeiling = laneMtus::ceilingOf,
    links: (NetStack) -> NativeLinks = NetStack::platformLinks,
): CoreServer {
    // Before the setup lane, a socket or a file: a serve whose option values cannot be honoured opens nothing.
    serverVerdictOn(options, tls, config.system).orRefuse()
    // The listener's own tallies: the caller's when it made them, else new ones with this serve.
    val ledgers = endpointLedgers()
    return heldUntilReturned<CoreServer, CoreServer>({ it.close() }) { hold ->
        withContext(setupLane) {
            // The address served on bounds every connection's datagrams: its interface's ceiling, or the largest
            // interface's for a wildcard. Each connection's discovery finds what its own path carries below it.
            val path = pathCeiling(port.localKey())
            val datagrams = options.datagramsOn(datagramSize, path)
            ServerSetup(
                port,
                tls,
                options.sizedBy(datagramSize),
                options.ceilingOn(datagramSize, path, datagrams),
                datagrams,
                factory,
                api,
                readPolicy,
                writePolicy,
                config,
                wrapIo,
                buffers,
                clock,
                driver,
                stack,
                links,
                batching,
                mismatch,
                sends,
                starter,
                currentCoroutineContext()[ServeWatch]?.watch ?: config.observe,
                ledgers,
            ).start().also { hold(it) }
        }
    }
}

/** The name of the server loop's thread. */
internal const val SERVER_THREAD = "quic-core-server"

/** The prefix of the names of a server's handler threads; the thread's number follows. */
internal const val SERVER_HANDLER_THREAD = "quic-core-server-handler"

/** What a server's next offer is. */
internal sealed interface ServerNext {
    class Offered(
        val connection: CoreConnection,
    ) : ServerNext

    /** The wait was over first. */
    data object Late : ServerNext

    /** The server stopped: nothing more is offered. */
    data object Stopped : ServerNext
}
