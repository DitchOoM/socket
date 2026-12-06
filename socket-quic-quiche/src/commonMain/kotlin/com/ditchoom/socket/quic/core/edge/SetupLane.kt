package com.ditchoom.socket.quic.core.edge

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.socket.quic.HandshakeBudget
import com.ditchoom.socket.quic.QuicError
import com.ditchoom.socket.quic.QuicOptions
import com.ditchoom.socket.quic.QuicheApi
import com.ditchoom.socket.quic.QuicheConfig
import com.ditchoom.socket.quic.Tracing
import com.ditchoom.socket.quic.core.conn.HandshakeRule
import com.ditchoom.socket.quic.core.conn.Offer
import com.ditchoom.socket.quic.core.loop.DEFAULT_CLIENT_LOOPS
import com.ditchoom.socket.quic.core.loop.LoopSet
import com.ditchoom.socket.quic.core.loop.Loops
import com.ditchoom.socket.quic.core.observe.Confined
import com.ditchoom.socket.quic.core.observe.Landed
import com.ditchoom.socket.quic.core.ready.NetStack
import com.ditchoom.socket.quic.core.ready.SetupLaneProof
import com.ditchoom.socket.quic.core.ready.loadNetStack
import com.ditchoom.socket.quic.trace.LateTraceSink
import com.ditchoom.socket.quic.trace.OffLoopTraceSink
import com.ditchoom.socket.quic.trace.QuicTraceRecorder
import com.ditchoom.socket.quic.trace.TraceCapture
import com.ditchoom.socket.quic.traceRecorderFor
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineName
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.coroutines.CoroutineContext
import kotlin.time.Duration

/**
 * Where every core connect's and serve's setup runs: opening sockets, reading trust anchors, loading the native library
 * and probing the route block, so none of it runs on a caller's thread, which may be a main thread. One setup at a time:
 * a herd of connects queues here and keeps one IO worker busy, instead of waking one worker per connect.
 */
private val laneDispatcher: CoroutineDispatcher = Dispatchers.IO.limitedParallelism(1)

/** The context of the setup lane: one thread at a time, whatever runs on it. */
internal val setupLane: CoroutineContext = laneDispatcher

/** Where a connect's application code runs before its setup: neither on the caller's thread nor on the setup lane. */
private val applicationCode = CoroutineScope(Dispatchers.IO + SupervisorJob() + CoroutineName("quic-core/application"))

/**
 * The trace capture [options] ask for, within what is left of [deadline]. The application's trace factory runs on an IO
 * worker of its own, never on the caller's thread, which may be a main thread, nor on the setup lane, so a factory that
 * blocks delays its own connect alone. A factory that throws fails its connect.
 */
internal suspend fun traceCaptureWithin(
    options: QuicOptions,
    deadline: ConnectDeadline,
): Kept<TraceCapture> =
    when (options.trace) {
        is Tracing.Off -> Kept.Got(TraceCapture.Off)
        is Tracing.Captured -> {
            val made = applicationCode.async { traceRecorderFor(options) }
            keptWithin(deadline.remaining(), release = {}) { made.await() }.also { made.cancel() }
        }
    }

/**
 * The trace capture of a connection a server accepts, made on the server's loop without running application code there.
 * Its recorder starts at once, onto a [LateTraceSink]; the trace factory runs on an IO worker of its own, and its sink is
 * bound once it returns, receiving the connection's events from the first. A factory that blocks delays only when its
 * events reach its sink, and one that throws leaves its connection untraced; neither delays a connection. A server's
 * capture names no qlog and no key log of the factory's, since quiche opens both before the connection's first datagram,
 * which the loop does not hold for the factory; the environment's directories still name them.
 */
internal fun acceptedTraceCapture(options: QuicOptions): TraceCapture =
    when (val trace = options.trace) {
        is Tracing.Off -> TraceCapture.Off
        is Tracing.Captured -> {
            val late = LateTraceSink()
            applicationCode.launch { runCatching { trace.capture.captureFor().sink }.fold(late::bind) { late.refuse() } }
            TraceCapture.On(QuicTraceRecorder(OffLoopTraceSink(late)))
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

    /** The set [loops] names: a caller's own, or the process's shared one, made on the first ask and kept. */
    fun loopsFor(loops: Loops): LoopSet =
        when (loops) {
            is Loops.Shared -> runtime().shared
            is LoopSet -> loops
        }

    /** The stack and the shared loops, made on the first ask. */
    private fun runtime(): Loaded.Runtime =
        when (val now = loaded) {
            is Loaded.Runtime -> now
            is Loaded.NotYet -> {
                val stack = loadNetStack()
                Loaded.Runtime(stack, LoopSet(DEFAULT_CLIENT_LOOPS, stack = stack)).also { loaded = it }
            }
        }

    /** What of the process's runtime the lane has loaded. */
    private sealed interface Loaded {
        data object NotYet : Loaded

        /** The stack and the shared loops on it. */
        class Runtime(
            val stack: NetStack,
            val shared: LoopSet,
        ) : Loaded
    }

    /** Whether the lane has loaded the quiche binding. */
    private sealed interface ApiLoad {
        data object NotYet : ApiLoad

        class Loaded(
            val api: QuicheApi,
        ) : ApiLoad
    }

    /** Runs [use] with the client config of [options] and [handshake] on [api], built on the first use of its plan. */
    fun <T> withClientConfig(
        api: QuicheApi,
        options: QuicOptions,
        handshake: HandshakeRule,
        factory: BufferFactory,
        use: (SharedConfig) -> T,
    ): T {
        val key = ConfigKey(api, clientConfigPlan(options, handshake))
        val config = configs.getOrPut(key) { SharedConfig(buildClientConfig(api, options, handshake, factory)) }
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

    /** A config connects share, lent to one lane block at a time. */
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
        suspend fun <T> run(block: suspend OnSetupLane.() -> T): T = withContext(setupLane) { lane.block() }

        /**
         * Runs [block] on the setup lane and waits for it until [bound] passes or the caller is cancelled, whichever is
         * first, without waiting for the lane to take it: a lane held by a blocking step delays neither. What [block]
         * returns after its caller left is [release]d on the lane; a block that fails releases what it made itself, and
         * its failure reaches a caller still waiting.
         */
        suspend fun <T> within(
            bound: Duration,
            release: (T) -> Unit,
            block: suspend OnSetupLane.() -> T,
        ): LaneAnswer<T> {
            val hand = LaneHand(release)
            val turn = LaneTurn()
            val task = handed.async { turn.take { hand.handOver { lane.block() } } }
            var waited = Waited.Cancelled
            try {
                withTimeoutOrNull(bound) { task.join() }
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

/**
 * A client connection set up on the [setupLane] and not yet started: nothing has been sent. Its caller [start]s it, off
 * the lane; one whose caller left is [release]d where the lane hands it over.
 */
internal class UnstartedClient(
    val client: StartedClient,
    private val parts: ClientParts,
    private val watch: () -> Unit,
) {
    /** Places the connection on its loop, which sends its first flight, and starts what follows its network. */
    fun start() {
        parts.start()
        watch()
    }

    /** Ends a connection that was never started: the server's chain is let go, and the parts are freed here. */
    fun release() {
        client.letGo()
        parts.releaseUnstarted()
    }
}

/** A client connection set up on the [setupLane]; its handshake is still to complete once it is started. */
internal class StartedClient(
    val client: CoreClient,
    private val offer: Offer,
    private val check: ServerCheck,
) {
    /**
     * On the caller's own context, so neither its early data nor a verifier runs on the lane: parks until the handshake
     * completes and the server passed its check, running the [options]' early-data block where [ServerCheck.connected]
     * says.
     */
    suspend fun established(
        serverName: String,
        options: QuicOptions,
        budget: HandshakeBudget,
    ): CoreClient {
        check.connected(options.resumption, offer, serverName, options, budget)
        return client
    }

    /** Ends a connection whose connect failed or was cancelled after it started; the server's chain is let go. */
    fun abandon() {
        check.letGo()
        client.connection.closeNow(QuicError.NoError)
    }

    /** Lets go of the server's chain of a connection never started. */
    fun letGo() = check.letGo()
}
