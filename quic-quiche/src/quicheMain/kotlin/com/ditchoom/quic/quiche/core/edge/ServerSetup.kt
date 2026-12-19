package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.io.Deadline
import com.ditchoom.io.loop.Poller
import com.ditchoom.io.loop.pool.FixedPool
import com.ditchoom.io.loop.pool.MemoryHold
import com.ditchoom.quic.QuicCloseCircumstance
import com.ditchoom.quic.QuicError
import com.ditchoom.quic.QuicOptions
import com.ditchoom.quic.QuicTlsConfig
import com.ditchoom.quic.quiche.NativeSocketRefusal
import com.ditchoom.quic.quiche.QuicheApi
import com.ditchoom.quic.quiche.QuicheConfig
import com.ditchoom.quic.quiche.ReceiveCeiling
import com.ditchoom.quic.quiche.core.conn.MismatchResponse
import com.ditchoom.quic.quiche.core.conn.SlotRules
import com.ditchoom.quic.quiche.core.demux.Admission
import com.ditchoom.quic.quiche.core.demux.ChunkMade
import com.ditchoom.quic.quiche.core.demux.Demux
import com.ditchoom.quic.quiche.core.demux.DemuxScratch
import com.ditchoom.quic.quiche.core.demux.EarlyHold
import com.ditchoom.quic.quiche.core.demux.InitialBacklog
import com.ditchoom.quic.quiche.core.demux.ResetTokens
import com.ditchoom.quic.quiche.core.demux.ServerConfig
import com.ditchoom.quic.quiche.core.demux.ServerParts
import com.ditchoom.quic.quiche.core.demux.Stateless
import com.ditchoom.quic.quiche.core.demux.Tokens
import com.ditchoom.quic.quiche.core.loop.DatagramClass
import com.ditchoom.quic.quiche.core.loop.Endpoint
import com.ditchoom.quic.quiche.core.loop.JdkViewsMade
import com.ditchoom.quic.quiche.core.loop.Loop
import com.ditchoom.quic.quiche.core.loop.LoopIds
import com.ditchoom.quic.quiche.core.loop.LoopIo
import com.ditchoom.quic.quiche.core.loop.LoopStart
import com.ditchoom.quic.quiche.core.loop.OwnBatch
import com.ditchoom.quic.quiche.core.loop.Readiness
import com.ditchoom.quic.quiche.core.loop.Route
import com.ditchoom.quic.quiche.core.loop.SlabSource
import com.ditchoom.quic.quiche.core.loop.SocketDiedNotice
import com.ditchoom.quic.quiche.core.loop.jdkViewsOf
import com.ditchoom.quic.quiche.core.loop.waitsOf
import com.ditchoom.quic.quiche.core.observe.LoopEnd
import com.ditchoom.quic.quiche.core.observe.ServerCounts
import com.ditchoom.quic.quiche.core.observe.ServerFacts
import com.ditchoom.quic.quiche.core.ready.NativePoller
import com.ditchoom.quic.quiche.core.ready.NetStack
import com.ditchoom.quic.quiche.core.ready.PollerOpened
import com.ditchoom.quic.quiche.core.ready.jdkPoller
import com.ditchoom.quic.quiche.core.sched.CallerLanes
import com.ditchoom.quic.quiche.core.sched.Entrant
import com.ditchoom.quic.quiche.core.sched.SendPort
import com.ditchoom.quic.quiche.core.sched.SendRule
import com.ditchoom.quic.quiche.core.sched.size
import com.ditchoom.quic.quiche.core.sched.storages
import com.ditchoom.quic.quiche.core.time.LoopClock
import com.ditchoom.quic.quiche.core.time.QuicheTime
import com.ditchoom.quic.quiche.core.udp.Addressed
import com.ditchoom.quic.quiche.core.udp.BatchLimits
import com.ditchoom.quic.quiche.core.udp.DatagramBatchIo
import com.ditchoom.quic.quiche.core.udp.ListenerPlan
import com.ditchoom.quic.quiche.core.udp.NativeIo
import com.ditchoom.quic.quiche.core.udp.PeerKeys
import com.ditchoom.quic.quiche.core.udp.ReceiveBatch
import com.ditchoom.quic.quiche.core.udp.ReceiveBuffer
import com.ditchoom.quic.quiche.core.udp.SendBatch
import com.ditchoom.quic.quiche.core.udp.SocketBuffers
import com.ditchoom.quic.quiche.encodeToNative
import com.ditchoom.quic.quiche.link.NativeLinks
import com.ditchoom.quic.tuning.UdpBatching
import com.ditchoom.sansio.PassCounter
import com.ditchoom.sansio.SystemEntropy
import com.ditchoom.sansio.Watch
import com.ditchoom.sansio.Where
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Runnable
import kotlinx.coroutines.channels.Channel

/** Everything [coreServe] builds, in order: memory first (so a factory without native memory fails before any socket), then the socket and the loop. */
internal class ServerSetup(
    private val port: ServerPort,
    private val tls: QuicTlsConfig,
    private val options: QuicOptions,
    /** What the server advertises it receives, and its connections' discovery probes up to. */
    private val ceiling: ReceiveCeiling,
    /** The largest datagram the server's buffers hold. */
    private val datagrams: DatagramClass,
    private val factory: BufferFactory,
    private val api: QuicheApi,
    private val readPolicy: Deadline,
    private val writePolicy: Deadline,
    private val config: ServerConfig,
    private val wrapIo: (DatagramBatchIo) -> DatagramBatchIo,
    private val buffers: SocketBuffers,
    private val clock: LoopClock,
    private val driver: LoopDriver,
    private val stack: NetStack,
    private val links: () -> NativeLinks,
    private val batching: UdpBatching,
    private val mismatch: MismatchResponse,
    private val sends: SendRule,
    private val starter: (Loop, String) -> LoopStart,
    /** Who the server and its connections tell their facts to: nobody unless the serve was observed. */
    private val observe: Watch = Watch.Off,
) {
    /** The memory this server holds from [factory]: freed by the setup's [SetupOwner] until the loop is built, then by the loop. */
    private val memory = EdgeMemory(factory)

    fun start(): CoreServer {
        var owner: SetupOwner = SetupOwner.Allocating(memory)
        try {
            return opened { owner = it }.also { owner = SetupOwner.Served }
        } finally {
            owner.endFailed(api)
        }
    }

    /** Builds the server, telling [moved] each time what the setup opened passes to a new owner. */
    private fun opened(moved: (SetupOwner) -> Unit): CoreServer {
        val batches = ServerBatches(memory, datagrams, port, sends)
        val limits = batches.limits
        val send = batches.send
        val lanes = batches.lanes
        val backlog = InitialBacklog(config.admission.backlog) { chunkOf(InitialBacklog.CHUNK_BYTES) }
        val scratch =
            DemuxScratch(
                memory.native(DemuxScratch.FIELDS_BYTES),
                memory.native(DemuxScratch.TOKEN_CAPACITY),
                memory.native(DemuxScratch.TOKEN_CAPACITY),
                memory.native(SCID_BYTES),
            )
        val loopIo =
            when (stack) {
                is NetStack.Jdk ->
                    when (val made = jdkViewsOf(stack, batches.receive)) {
                        is JdkViewsMade.Made -> LoopIo.Jdk(made.views)
                        is JdkViewsMade.NotJdkMemory ->
                            raise(Raised.FactoryNotNative(batches.receive[0].bytes.owner), QuicCloseCircumstance.HandshakeFailed)
                    }
                is NetStack.Native ->
                    LoopIo.Native(
                        stack.shim,
                        memory.native(NativeIo.RECV_RECORD * NativeIo.MAX_RECEIVE),
                        List(1 + lanes.size) {
                            memory.native(NativeIo.SEND_RECORD * if (it == 0) limits.maxDatagrams else batches.callerLimits.maxDatagrams)
                        },
                        links,
                    )
            }
        val poller =
            when (stack) {
                is NetStack.Jdk -> jdkPoller(stack)
                is NetStack.Native ->
                    when (val opened = NativePoller.open(stack.shim, READY_EVENTS)) {
                        is PollerOpened.Opened -> opened.poller
                        is PollerOpened.Refused ->
                            raise(Raised.SocketRefused(NativeSocketRefusal(opened.refusal)), QuicCloseCircumstance.HandshakeFailed)
                    }
            }
        moved(SetupOwner.Polled(memory, poller))
        val quicheConfig = api.configNew(QUIC_V1)
        moved(SetupOwner.Configured(memory, poller, quicheConfig))
        configureServer(api, quicheConfig, tls, options, factory, handshake, ceiling)
        val socket = port.open(loopIo, memory, buffers, batching, limits.maxDatagrams, factory)
        val sends = listOf(send.storage) + lanes.storages()
        // The plan is made before the listener's table: its slots are the sockets the bounds and descriptors left allow.
        val plan = socket.listenerPlan(config.socketBounds, config.sockets, memory)
        val socketIo =
            socket.ioOf(
                sends,
                MAX_PEERS_CACHED,
                PeerKeys.SERVER_SETS,
                SocketRole.Server(plan.bounds.slots, SlabSource(limits, factory).also { memory.alsoReleases(it::free) }),
                poller::wake,
            )
        moved(SetupOwner.Opened(memory, poller, quicheConfig, socketIo.io))
        return serve(socket, socketIo, poller, quicheConfig, limits, send, lanes, batches.receive, backlog, scratch, plan, moved)
    }

    private fun serve(
        socket: StackSocket,
        socketIo: SocketIo,
        poller: Poller,
        quicheConfig: QuicheConfig,
        limits: BatchLimits,
        send: SendBatch,
        lanes: CallerLanes,
        receiveBuffers: List<ReceiveBuffer>,
        backlog: InitialBacklog,
        scratch: DemuxScratch,
        plan: ListenerPlan,
        /** Told each time what the setup opened passes to a new owner. */
        moved: (SetupOwner) -> Unit,
    ): CoreServer {
        val localKey = socket.local()
        val local = localKey.encodeToNative(factory)
        moved(SetupOwner.Addressed(memory, poller, quicheConfig, socketIo.io, local))
        // The loop alone draws from it: a shared source's lock would let a client thread hold up the receive phase.
        val ids = SystemEntropy.unshared()
        val passes = PassCounter()
        val serverFacts = ServerFacts.of(observe, Where.Server(localKey.port), passes)
        val counts = ServerCounts(serverFacts)
        val resets = ResetTokens(config.statelessReset, ids)
        val stateless = Stateless(api, Tokens.of(config, factory, ids), ids, resets, localKey, counts)
        val hold =
            MemoryHold<LoopEnd>(
                Runnable {
                    stateless.free()
                    api.configFree(quicheConfig)
                    local.free()
                    memory.freeAll()
                },
            )
        moved(SetupOwner.Held(poller, socketIo.io, hold))
        val io = wrapIo(socketIo.io)
        val loop =
            Loop(
                id = LoopIds.next(),
                name = SERVER_THREAD,
                poller = poller,
                clock = clock,
                receive = ReceiveBatch(FixedPool(limits.maxDatagrams) { receiveBuffers[it] }, limits),
                freeOnStop = { end -> hold.founding.release(end) },
                time = QuicheTime.of(api, clock),
                handlerStallBound = config.handlerStallBound,
                passes = passes,
            )
        moved(SetupOwner.Built(loop, socketIo.io))
        val sendPort = SendPort(io, loop.port, lanes, SocketDiedNotice(), loop.counts, loop.callerCounts)
        // A connection no application took (the offer reached a stopped server, or the server stopped with it queued) is
        // given back: what an ended one holds for its readers is freed, and a live one is closed.
        val accepted = Channel<CoreConnection>(Channel.UNLIMITED, onUndeliveredElement = ::givenBack)
        val handlers = ServerHandlers(config.handlers, driver, loop, config.handlerStallBound, clock)
        val edge = ServerEdge(options, factory, readPolicy, writePolicy, accepted, handlers.seats, config.clocks, observe)
        val parts =
            ServerParts(
                SlotRules.forWaits(
                    waitsOf(stack),
                    handshake,
                    closeChoiceOf(options),
                    datagramRuleOf(options),
                    keepAliveRuleOf(options),
                    earlyDataRuleOf(options),
                    config.ack,
                    mismatch,
                    options.abortCodes.writeCut,
                ),
                factory,
                config.flight,
                memory.loopMemory(config.flightArenaBytes, datagrams, passes),
                loop.port,
                sendPort,
                clock,
                loop.time,
                Entrant.loopTurn(loop.id, 1),
                quicheConfig,
                local,
                localKey,
                config.clocks,
                observe,
                passes,
            )
        val admission =
            Admission(api, config.admission, backlog, EarlyHold { chunkOf(EarlyHold.BYTES) }, parts, edge.hooks, hold, ids, resets, counts)
        val demux = Demux(admission, stateless, scratch, loop.port, clock, counts, parts.rules.close)
        val stopped = CompletableDeferred<Unit>()
        val finished =
            Runnable {
                accepted.close()
                // The server's stop is the listener's: connections still queued for an accept are given back.
                while (true) accepted.tryReceive().getOrNull()?.let(::givenBack) ?: break
                handlers.pool.stop()
                stopped.complete(Unit)
            }
        val readiness =
            when (driver) {
                LoopDriver.OwnThread -> socket.readiness()
                LoopDriver.Caller -> Readiness.EveryPass
            }
        val left = Runnable { loop.close(finished) }
        val route = Route.Demux(demux, OwnBatch(send), plan.planner, plan.listener)
        loop.place(Endpoint(socketIo.refs, io, sendPort, route, left, readiness, socket.ownership()))
        moved(SetupOwner.Placed(loop))
        when (driver) {
            LoopDriver.OwnThread -> {
                // A refusal leaves the placed loop the owner: its stop here releases everything once.
                starter(loop, SERVER_THREAD).raiseIfRefused()
                moved(SetupOwner.Started(loop))
            }
            // The caller's first pass would place the socket only after that pass's receive: place it now.
            LoopDriver.Caller -> loop.pass(clock.now())
        }
        return CoreServer(localKey.port, loop, demux, counts, accepted, socket.report(localKey.port), stopped, handlers.pool, socket.hold())
    }

    /** A chunk of the Initial backlog: at setup, then on the loop thread, which owns [memory] from its start. */
    private fun chunkOf(bytes: Int): ChunkMade =
        when (val made = memory.more(bytes)) {
            is Addressed.Native -> ChunkMade.Made(made.bytes)
            is Addressed.NotAddressable -> ChunkMade.Refused
        }

    /** The handshake rule every connection of this server is built with. */
    private val handshake = serverHandshakeRule(options)

    private companion object {
        const val QUIC_V1 = 1
        const val SCID_BYTES = 16
        const val MAX_PEERS_CACHED = 1 shl 16
        const val READY_EVENTS = 64 // The ready sockets one native wait reports: the listener and its members (32 at most).
    }
}

/** A connection nobody accepted: closed without waiting, and what it holds for readers goes back to the pool. */
private fun givenBack(connection: CoreConnection) = connection.abandon(QuicError.NoError)
