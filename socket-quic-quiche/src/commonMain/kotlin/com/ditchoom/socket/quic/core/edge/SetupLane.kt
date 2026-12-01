package com.ditchoom.socket.quic.core.edge

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.socket.quic.HandshakeBudget
import com.ditchoom.socket.quic.QuicError
import com.ditchoom.socket.quic.QuicOptions
import com.ditchoom.socket.quic.QuicheApi
import com.ditchoom.socket.quic.QuicheConfig
import com.ditchoom.socket.quic.core.conn.HandshakeRule
import com.ditchoom.socket.quic.core.conn.Offer
import com.ditchoom.socket.quic.core.loop.DEFAULT_CLIENT_LOOPS
import com.ditchoom.socket.quic.core.loop.LoopSet
import com.ditchoom.socket.quic.core.loop.Loops
import com.ditchoom.socket.quic.core.observe.Confined
import com.ditchoom.socket.quic.core.ready.NetStack
import com.ditchoom.socket.quic.core.ready.SetupLaneProof
import com.ditchoom.socket.quic.core.ready.loadNetStack
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlinx.coroutines.withContext
import kotlin.coroutines.CoroutineContext

/**
 * Where every core connect's and serve's setup runs: opening sockets, reading trust anchors, loading the native library
 * and probing the route block, so none of it runs on a caller's thread, which may be a main thread. One setup at a time:
 * a herd of connects queues here and keeps one IO worker busy, instead of waking one worker per connect.
 */
private val laneDispatcher: CoroutineDispatcher = Dispatchers.IO.limitedParallelism(1)

/** The context of the setup lane: one thread at a time, whatever runs on it. */
internal val setupLane: CoroutineContext = laneDispatcher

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
        val config = configs.remove(key) ?: SharedConfig(buildClientConfig(api, options, handshake, factory))
        configs[key] = config
        while (configs.size > CONFIGS_KEPT) {
            val oldest = configs.keys.first()
            configs.remove(oldest)?.let { oldest.api.configFree(it.config) }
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

        /** Runs [block] on the setup lane. */
        suspend fun <T> run(block: suspend OnSetupLane.() -> T): T = withContext(setupLane) { lane.block() }

        /** The client configs kept: one per distinct plan in use, and the bound on what a process holds. */
        const val CONFIGS_KEPT = 16
    }
}

/** A client connection set up and started on the [setupLane]; its handshake is still to complete. */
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
}
