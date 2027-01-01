package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.bytes
import com.ditchoom.io.Deadline
import com.ditchoom.io.loop.Poller
import com.ditchoom.io.loop.pool.MemoryHold
import com.ditchoom.quic.QuicCloseCircumstance
import com.ditchoom.quic.QuicError
import com.ditchoom.quic.QuicServerOptions
import com.ditchoom.quic.QuicTlsConfig
import com.ditchoom.quic.quiche.ClientChainTrust
import com.ditchoom.quic.quiche.NativeSocketRefusal
import com.ditchoom.quic.quiche.QuicheApi
import com.ditchoom.quic.quiche.QuicheConfig
import com.ditchoom.quic.quiche.ReceiveCeiling
import com.ditchoom.quic.quiche.clientChainTrust
import com.ditchoom.quic.quiche.core.conn.ChainSource
import com.ditchoom.quic.quiche.core.conn.Ledgers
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
import com.ditchoom.quic.quiche.core.loop.Loop
import com.ditchoom.quic.quiche.core.loop.LoopIds
import com.ditchoom.quic.quiche.core.loop.LoopStart
import com.ditchoom.quic.quiche.core.loop.OwnBatch
import com.ditchoom.quic.quiche.core.loop.Readiness
import com.ditchoom.quic.quiche.core.loop.ReceiveRest
import com.ditchoom.quic.quiche.core.loop.Route
import com.ditchoom.quic.quiche.core.loop.SocketDiedNotice
import com.ditchoom.quic.quiche.core.loop.loopIo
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
import com.ditchoom.quic.quiche.core.time.LoopClock
import com.ditchoom.quic.quiche.core.time.QuicheTime
import com.ditchoom.quic.quiche.core.udp.Addressed
import com.ditchoom.quic.quiche.core.udp.EndpointLinks
import com.ditchoom.quic.quiche.core.udp.ReceiveBatch
import com.ditchoom.quic.quiche.core.udp.SendBatch
import com.ditchoom.quic.quiche.core.udp.SocketBuffers
import com.ditchoom.quic.quiche.encodeToNative
import com.ditchoom.quic.quiche.link.NativeLinks
import com.ditchoom.quic.quiche.trace.TraceMemory
import com.ditchoom.quic.tuning.UdpBatching
import com.ditchoom.sansio.PassCounter
import com.ditchoom.sansio.SystemEntropy
import com.ditchoom.sansio.Watch
import com.ditchoom.sansio.Where
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Runnable

/** Everything [coreServe] builds, in order: memory first (so a factory without native memory fails before any socket), then the socket and the loop. */
internal class ServerSetup(
    private val port: ServerPort,
    private val tls: QuicTlsConfig,
    private val options: QuicServerOptions,
    /** What the server advertises it receives, and its connections' discovery probes up to. */
    private val ceiling: ReceiveCeiling,
    /** The largest datagram the server's buffers hold. */
    private val datagrams: DatagramClass,
    private val factory: BufferFactory,
    private val api: QuicheApi,
    private val readPolicy: Deadline,
    private val writePolicy: Deadline,
    private val config: ServerConfig,
    private val wrapIo: (EndpointLinks) -> EndpointLinks,
    private val buffers: SocketBuffers,
    private val clock: LoopClock,
    private val driver: LoopDriver,
    private val stack: NetStack,
    private val links: (NetStack) -> NativeLinks,
    private val batching: UdpBatching,
    private val mismatch: MismatchResponse,
    private val sends: SendRule,
    private val starter: (Loop, String) -> LoopStart,
    /** Who the server and its connections tell their facts to: nobody unless the serve was observed. */
    private val observe: Watch = Watch.Off,
    /** The listener's own tallies, made with it: its socket and its connections are counted in them. */
    private val ledgers: Ledgers,
) {
    /** The memory this server holds from [factory]: freed by the setup's [SetupOwner] until the loop is built, then by the loop. */
    private val memory = EdgeMemory(factory)
    private val opening = factory.whileOpening()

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
        val traces = serverTraceMemory(options, config.clocks, memory)
        val batches = ServerBatches(memory, datagrams, port, sends)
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
        val loopIo = stack.loopIo(links)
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
        configureServer(api, quicheConfig, tls, options, opening, handshake, ceiling, config.system)
        val socket = port.open(loopIo, buffers, batching, factory)
        moved(SetupOwner.Bound(memory, poller, quicheConfig, socket))
        val socketIo =
            socket.ioOf(
                ledgers.links,
                poller::wake,
            )
        moved(SetupOwner.Opened(memory, poller, quicheConfig, socketIo.io))
        return serve(socket, socketIo, poller, quicheConfig, send, lanes, batches.receive, backlog, scratch, traces, moved)
    }

    private fun serve(
        socket: StackSocket,
        socketIo: SocketIo,
        poller: Poller,
        quicheConfig: QuicheConfig,
        send: SendBatch,
        lanes: CallerLanes,
        receive: ReceiveBatch,
        backlog: InitialBacklog,
        scratch: DemuxScratch,
        traces: TraceMemory,
        /** Told each time what the setup opened passes to a new owner. */
        moved: (SetupOwner) -> Unit,
    ): CoreServer {
        val localKey = socket.local()
        val local = localKey.encodeToNative(opening)
        moved(SetupOwner.Addressed(memory, poller, quicheConfig, socketIo.io, local))
        // The loop alone draws from it: a shared source's lock would let a client thread hold up the receive phase.
        val ids = SystemEntropy.unshared()
        val passes = PassCounter()
        val serverFacts = ServerFacts.of(observe, Where.Server(localKey.port), passes)
        val counts = ServerCounts(serverFacts)
        val resets = ResetTokens(config.statelessReset, ids)
        val stateless = Stateless(api, Tokens.of(config, opening, ids), ids, resets, localKey, counts)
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
                receive = receive,
                freeOnStop = { end -> hold.founding.release(end) },
                time = QuicheTime.of(api, clock),
                handlerStallBound = config.handlerStallBound,
                passes = passes,
            )
        moved(SetupOwner.Built(loop, socketIo.io))
        val sendPort =
            SendPort(io, loop.port, lanes, SocketDiedNotice(), loop.counts, loop.callerCounts)
        // [finished] empties it, and an offer that comes later gives its connection back itself.
        val accepted = AcceptLine<CoreConnection>(options.acceptQueue, config.waitingRoom)
        val handlers = ServerHandlers(config.handlers, driver, loop, config.handlerStallBound, clock)
        val clients = clientChainTrust(tls.clientAuth, config.system)
        val edge =
            ServerEdge(
                options,
                factory,
                readPolicy,
                writePolicy,
                accepted,
                counts,
                handlers.seats,
                config.clocks,
                observe,
                ledgers,
                traces,
                clients,
                handshake.bound,
                config.judges,
            )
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
                    options.idleTimeout,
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
                ledgers,
                when (clients) {
                    is ClientChainTrust.AfterHandshake -> ChainSource.Copied(factory)
                    is ClientChainTrust.InHandshake -> ChainSource.NotAsked
                },
            )
        val admission =
            Admission(
                api,
                config.admission,
                backlog,
                EarlyHold {
                    chunkOf(EarlyHold.BYTES)
                },
                parts,
                edge.hooks,
                hold,
                ids,
                resets,
                counts,
                config.addressValidation,
            )
        val demux = Demux(admission, accepted, stateless, scratch, loop.port, clock, counts, parts.rules.close)
        val stopped = CompletableDeferred<Unit>()
        val finished =
            Runnable {
                accepted.close()
                // The server's stop is the listener's: connections still queued for an accept are given back.
                accepted.drain(::givenBack)
                handlers.pool.stop()
                stopped.complete(Unit)
            }
        val readiness =
            when (driver) {
                LoopDriver.OwnThread -> socket.readiness()
                LoopDriver.Caller -> Readiness.EveryPass
            }
        val left = Runnable { loop.close(finished) }
        val route = Route.Demux(demux, OwnBatch(send), ReceiveRest(loop.port, counts::receiveRests))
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
        return CoreServer(
            localKey.port,
            loop,
            demux,
            counts,
            accepted,
            socket.report(localKey.port),
            stopped,
            handlers.pool,
            socket.hold(),
            config.clocks,
            ledgers,
        )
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
        const val READY_EVENTS = 64 // The ready sockets one native wait reports: the listener and its members (32 at most).
    }
}

/** A connection nobody accepted: a live one is closed without waiting, and what it holds for readers goes back to the pool. */
private fun givenBack(connection: CoreConnection) = connection.abandon(QuicError.NoError)
