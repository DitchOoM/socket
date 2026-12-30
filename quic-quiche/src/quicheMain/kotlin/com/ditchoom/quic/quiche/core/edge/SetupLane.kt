@file:Suppress("ktlint:standard:backing-property-naming") // `val _ =` drops an answer on purpose
@file:OptIn(InternalIoApi::class, ExperimentalSansIoApi::class)

package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.io.Begins
import com.ditchoom.io.Clocks
import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.loop.Confined
import com.ditchoom.quic.QuicClientOptions
import com.ditchoom.quic.QuicOptions
import com.ditchoom.quic.QuicServerOptions
import com.ditchoom.quic.Tracing
import com.ditchoom.quic.quiche.QuicheApi
import com.ditchoom.quic.quiche.QuicheConfig
import com.ditchoom.quic.quiche.ReceiveCeiling
import com.ditchoom.quic.quiche.core.conn.HandshakeRule
import com.ditchoom.quic.quiche.core.loop.DEFAULT_CLIENT_LOOPS
import com.ditchoom.quic.quiche.core.loop.DatagramClass
import com.ditchoom.quic.quiche.core.loop.LoopSet
import com.ditchoom.quic.quiche.core.loop.Loops
import com.ditchoom.quic.quiche.core.observe.Landed
import com.ditchoom.quic.quiche.core.ready.NetStack
import com.ditchoom.quic.quiche.core.ready.SetupLaneProof
import com.ditchoom.quic.quiche.core.ready.loadNetStack
import com.ditchoom.quic.quiche.core.time.MonotonicClock
import com.ditchoom.quic.quiche.letGo
import com.ditchoom.quic.quiche.prepareOpenRefusals
import com.ditchoom.quic.quiche.trace.CallTurns
import com.ditchoom.quic.quiche.trace.LateRecorderSink
import com.ditchoom.quic.quiche.trace.QuicTraceRecorder
import com.ditchoom.quic.quiche.trace.TraceCapture
import com.ditchoom.quic.quiche.trace.TraceMemory
import com.ditchoom.quic.quiche.trace.Turn
import com.ditchoom.quic.quiche.trace.Untraced
import com.ditchoom.quic.quiche.traceRecorderFor
import com.ditchoom.sansio.ExperimentalSansIoApi
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineName
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.withContext
import kotlin.coroutines.CoroutineContext
import kotlin.time.TimeSource

/**
 * Where every core connect's and serve's setup runs: opening sockets, reading trust anchors, loading the native library
 * and probing the route block, so none of it runs on a caller's thread, which may be a main thread. One setup at a time:
 * a herd of connects queues here and keeps one IO worker busy, instead of waking one worker per connect. A setup that waits for the
 * platform to make its socket suspends ([openClientLink]), so the lane goes on with the others, and with the connections' network news.
 */
private val laneDispatcher: CoroutineDispatcher = Dispatchers.IO.limitedParallelism(1)

/** The context of the setup lane: one thread at a time, whatever runs on it. */
internal val setupLane: CoroutineContext = laneDispatcher

/** The host's interface MTUs, read and written only on the setup lane: by a connect through [OnSetupLane.mtus], by a serve. */
internal val laneMtus = HostMtus()

/**
 * Where the application's trace factories run, neither on a caller's thread nor on the setup lane: on 16 threads of the process at most, for a
 * peer that connects must not decide how many there are. While 16 factories are stuck the others wait: the connections a server accepts go on, and
 * lose their oldest events once 1,024 wait, one that ends while its factory waits is untraced and counted ([Untraced]), and a traced connect fails at its deadline.
 */
private val factoryCalls = CallTurns(16, Begins.WhileActive, "quic-trace-factory")

/** The connections of the process that a server accepted and nobody traced, for their factory was never asked. */
private val untracedConnections = Untraced()

/**
 * The trace capture [options] ask for, within what is left of [deadline]. The application's trace factory runs on an IO
 * worker ([factoryCalls]), never on the caller's thread, which may be a main thread, nor on the setup lane, so a factory that
 * blocks delays its own connect alone, but for 16 at once. A factory that throws fails its connect, and so does a capture whose own factory
 * cannot make its memory. The caller lets go of what it got.
 */
internal suspend fun traceCaptureWithin(
    options: QuicOptions,
    deadline: ConnectDeadline,
): Kept<TraceMemory.Made<TraceCapture>> =
    when (options.trace) {
        is Tracing.Off -> Kept.Got(TraceMemory.Made.Ok(TraceCapture.Off))
        is Tracing.Captured -> {
            val hand = LaneHand<TraceMemory.Made<TraceCapture>> { it.letGo() }
            val made = CompletableDeferred<TraceMemory.Made<TraceCapture>>()
            val work = suspend { hand.handOver { traceRecorderFor(options, deadline.clocks) } }
            val call = Turn({ val _ = runCatching { work() }.fold(made::complete, made::completeExceptionally) }, made::cancel)
            factoryCalls.start(call)
            var kept: Kept<TraceMemory.Made<TraceCapture>> = Kept.Late
            try {
                keptWithin(deadline.until, release = {}) { made.await() }.also { kept = it }
            } finally {
                val closed = hand.close()
                when (kept) {
                    // It landed, and is the caller's.
                    is Kept.Got -> Unit
                    // The caller leaves without it: what landed meanwhile is let go of here, and what lands later where it lands.
                    is Kept.Late -> {
                        call.place.cancel()
                        when (closed) {
                            is HandState.Landed -> closed.value.letGo()
                            is HandState.Left, is HandState.Failed -> Unit
                        }
                    }
                }
            }
        }
    }

/**
 * The trace capture of a connection a server accepts, made on the server's loop without running application code there.
 * Its recorder starts at once, onto a [LateRecorderSink]; the trace factory runs on one of the [factories], and its sink is
 * bound once it returns, receiving the connection's events from the first. A factory that blocks delays only when its
 * events reach its sink, and one that throws leaves its connection untraced; neither delays a connection. A server's
 * capture names no qlog and no key log of the factory's, since quiche opens both before the connection's first datagram,
 * which the loop does not hold for the factory; the environment's directories still name them. It is a holder of the
 * [memory] the server took for its capture when it was set up, so nothing is allocated for it here.
 */
internal fun acceptedTraceCapture(
    options: QuicServerOptions,
    marks: TimeSource,
    memory: TraceMemory,
    factories: CallTurns = factoryCalls,
    untraced: Untraced = untracedConnections,
): TraceCapture =
    when (val trace = options.trace) {
        is Tracing.Off -> TraceCapture.Off
        is Tracing.Captured ->
            when (val held = memory.another()) {
                TraceMemory.Another.Over -> TraceCapture.Off
                is TraceMemory.Another.One -> {
                    val late = held.memory.lateSink()
                    val start = marks.markNow()
                    val call =
                        Turn(
                            {
                                runCatching { trace.capture.captureFor().sink }.onSuccess {
                                    untraced.tell(late, start.elapsedNow())
                                    late.bind(it)
                                }
                            },
                            late::refuse,
                            neverCame = {
                                untraced.add()
                                late.refuse()
                            },
                        )
                    // Never throws here, on the loop: where no thread can be started the connection is untraced.
                    factories.start(call)
                    TraceCapture.On(
                        QuicTraceRecorder(late, start),
                        memory = held.memory,
                        writes = trace.capture.writes,
                        factory = call.place,
                    )
                }
            }
    }

/** A server's part in its capture's memory, let go of with its own [memory]. A capture whose factory cannot make it fails the serve. */
internal fun serverTraceMemory(
    options: QuicServerOptions,
    clocks: Clocks,
    memory: EdgeMemory,
): TraceMemory =
    when (val trace = options.trace) {
        is Tracing.Off -> TraceMemory.InPlace
        is Tracing.Captured ->
            when (val made = TraceMemory.of(trace.capture.writes, clocks)) {
                is TraceMemory.Made.Ok -> made.value.also { memory.alsoReleases(it::letGo) }
                is TraceMemory.Made.Refused -> refuse(made.refusal)
            }
    }

/**
 * Code on the setup lane, and the only way to the quiche client configs connects share. Its one instance is handed to
 * the block [run] runs and to nothing else.
 *
 * quiche's `connect` takes its config exclusively (`&mut Config`) and reads it while it builds the connection, so a
 * shared config is used by one connect at a time: [withClientConfig] hands it to a block that cannot suspend, so no
 * other lane block, which is the only other code that reaches it, runs in between. A connection keeps nothing of the
 * config but a reference on its TLS context, which quiche takes at connect; the config is freed once [CONFIGS_KEPT]
 * newer plans have been used, whatever connections it made are still open.
 */
@Confined
internal class OnSetupLane private constructor() : SetupLaneProof() {
    /** The configs kept, least recently used first. */
    private val configs = LinkedHashMap<ConfigKey, SharedConfig>()

    /** The routes probed on the lane, which a herd of connects to one peer shares. */
    val routes = RouteAnswers()

    /** The host's interface MTUs, which bound each connection's datagrams. */
    val mtus: HostMtus get() = laneMtus

    /**
     * The lane, with what a failure's mapping reads made: every block the lane runs begins here, before it opens a socket. Reads
     * of a reference once it is made.
     */
    private fun prepared(): OnSetupLane {
        if (refusals == Refusals.NotYet && prepareOpenRefusals()) refusals = Refusals.Made
        return this
    }

    /** Whether what a failure's mapping reads is made and kept, read and written only on the lane. */
    private var refusals: Refusals = Refusals.NotYet

    private enum class Refusals { NotYet, Made }

    /** What the lane has loaded of the process's runtime, read and written only on the lane. */
    private var loaded: Loaded = Loaded.NotYet

    /** Whether the lane has loaded the quiche binding, read and written only on the lane. */
    private var api: ApiLoad = ApiLoad.NotYet

    /** The process's stack: made on the first ask, which loads its native shim, and kept. */
    val netStack: NetStack
        get() = runtime().stack

    /** The process's quiche binding: loaded on the first ask, and kept. */
    val quicheApi: QuicheApi
        get() =
            when (val now = api) {
                is ApiLoad.Loaded -> now.api
                is ApiLoad.NotYet -> loadCoreQuicheApi().also { api = ApiLoad.Loaded(it) }
            }

    /**
     * The set [loops] names: a caller's own, or the process's shared set of [datagrams], made on its first ask and kept.
     * The shared sets are one per class, so loops that never carry a jumbo datagram hold none of its memory.
     */
    fun loopsFor(
        loops: Loops,
        datagrams: DatagramClass,
    ): LoopSet =
        when (loops) {
            is Loops.Shared -> runtime().shared(datagrams)
            is LoopSet -> loops
        }

    /** The process's shared sets made so far, one per class asked for. */
    fun sharedSets(): List<LoopSet> =
        when (val now = loaded) {
            is Loaded.Runtime -> now.made()
            is Loaded.NotYet -> emptyList()
        }

    /** The stack and the shared loops, made on the first ask. */
    private fun runtime(): Loaded.Runtime =
        when (val now = loaded) {
            is Loaded.Runtime -> now
            is Loaded.NotYet -> {
                val process = loadNetStack()
                Loaded.Runtime(process).also { loaded = it }
            }
        }

    /** What of the process's runtime the lane has loaded. */
    private sealed interface Loaded {
        data object NotYet : Loaded

        /**
         * The process's stack, which a server's and the shared client loops run on: a set per [DatagramClass], each made on
         * its first ask.
         */
        class Runtime(
            val stack: NetStack,
        ) : Loaded {
            private val sets = HashMap<DatagramClass, LoopSet>()

            fun shared(datagrams: DatagramClass): LoopSet =
                sets.getOrPut(datagrams) { LoopSet(DEFAULT_CLIENT_LOOPS, clock = MonotonicClock, stack = stack, datagrams = datagrams) }

            fun made(): List<LoopSet> = sets.values.toList()
        }
    }

    /** Whether the lane has loaded the quiche binding. */
    private sealed interface ApiLoad {
        data object NotYet : ApiLoad

        class Loaded(
            val api: QuicheApi,
        ) : ApiLoad
    }

    /** Anonymous connects share a config. A credentialed connect gets its own, released once quiche takes its TLS reference. */
    fun <T> withClientConfig(
        api: QuicheApi,
        options: QuicClientOptions,
        handshake: HandshakeRule,
        ceiling: ReceiveCeiling,
        factory: BufferFactory,
        credentials: ClientIdentityLoan,
        use: (SharedConfig) -> T,
    ): T {
        if (credentials is ClientIdentityLoan.Presenting) {
            val config = buildClientConfig(api, options, handshake, factory, ceiling)
            try {
                credentials.install(api, config, factory)
                return use(SharedConfig(config))
            } finally {
                api.configFree(config)
            }
        }
        val key = ConfigKey(api, clientConfigPlan(options, handshake, ceiling))
        val config = configs.getOrPut(key) { SharedConfig(buildClientConfig(api, options, handshake, factory, ceiling)) }
        // The plan just used goes last, so the first is the least recently used.
        configs.remove(key)
        configs[key] = config
        while (configs.size > CONFIGS_KEPT) {
            val oldest = configs.keys.first()
            val dropped = configs.getValue(oldest)
            configs.remove(oldest)
            oldest.api.configFree(dropped.config)
        }
        return use(config)
    }

    /** A config lent to one setup lane block. A private config is never put in the map. */
    class SharedConfig(
        val config: QuicheConfig,
    )

    /** A plan on the api that built its config: a handle of one api means nothing to another. */
    private data class ConfigKey(
        val api: QuicheApi,
        val plan: ClientConfigPlan,
    )

    companion object {
        private val lane = OnSetupLane()

        /** Where the blocks [within] hands over run: under no caller's job, so a caller leaves without waiting for its block. */
        private val handed = CoroutineScope(setupLane + SupervisorJob() + CoroutineName("quic-core/setup"))

        /** Runs [block] on the setup lane; a caller cancelled meanwhile returns once the lane has taken [block] and ended it. */
        suspend fun <T> run(block: suspend OnSetupLane.() -> T): T = withContext(setupLane) { lane.prepared().block() }

        /**
         * Runs [block] on the setup lane and waits for it until [until] comes, the moment the caller's deadline
         * is, or the caller is cancelled, whichever is first, without waiting for the lane to take it: a lane held by a
         * blocking step delays neither. What [block]
         * returns after its caller left is [release]d on the lane; a block that fails releases what it made itself, and
         * its failure reaches a caller still waiting.
         */
        suspend fun <T> within(
            until: Until,
            release: (T) -> Unit,
            block: suspend OnSetupLane.() -> T,
        ): LaneAnswer<T> {
            val hand = LaneHand(release)
            val turn = LaneTurn(until.clocks.marks)
            val task = handed.async { turn.take { hand.handOver { lane.prepared().block() } } }
            var waited = Waited.Cancelled
            try {
                joinWithin(until, task)
                waited = Waited.Ended
                return when (val closed = hand.close()) {
                    is HandState.Landed -> LaneAnswer.Done(closed.value)
                    // The block failed: awaiting it raises its failure here.
                    is HandState.Failed -> LaneAnswer.Done(task.await())
                    // The block still runs, and keeps what it makes.
                    is HandState.Left -> LaneAnswer.Late(turn.held()).also { task.cancel() }
                }
            } finally {
                when (waited) {
                    Waited.Ended -> Unit
                    Waited.Cancelled ->
                        when (val closed = hand.close()) {
                            is HandState.Landed -> release(closed.value)
                            is HandState.Left, is HandState.Failed -> task.cancel()
                        }
                }
            }
        }

        /**
         * Returns once [task] ended or [until] came, whichever is first. It is a moment of the clock the
         * caller's deadline reads, so a deadline on a clock of its own (a simulation's) and this wait pass together.
         */
        private suspend fun joinWithin(
            until: Until,
            task: Job,
        ) {
            val end =
                when (until) {
                    is Until.Never -> return task.join()
                    is Until.At -> until
                }
            coroutineScope {
                // Started now, not dispatched later, so the wait is armed before the caller first suspends.
                val timer =
                    launch(start = CoroutineStart.UNDISPATCHED) {
                        end.comes()
                    }
                select<Unit> {
                    task.onJoin { }
                    timer.onJoin { }
                }
                timer.cancel()
            }
        }

        /** Suspends until every block [within] handed to the lane so far has ended, with what it released. */
        suspend fun handedEnded() {
            val blocks = handed.coroutineContext.job.children
            for (block in blocks.toList()) block.join()
        }

        /** Whether the caller's wait in [within] ended, or the caller was cancelled in it. */
        private enum class Waited { Ended, Cancelled }

        /** The client configs kept: one per distinct plan in use, and the bound on what a process holds. */
        const val CONFIGS_KEPT = 16
    }
}
