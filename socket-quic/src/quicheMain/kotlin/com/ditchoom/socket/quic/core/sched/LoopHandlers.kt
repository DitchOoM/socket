package com.ditchoom.socket.quic.core.sched

import com.ditchoom.socket.quic.session.QuicSessionId
import kotlinx.coroutines.Runnable
import kotlin.time.Duration

/** Which threads run an endpoint's stream handlers. */
internal enum class HandlerChoice {
    /** The endpoint's own worker threads: a handler that blocks holds up its connection alone. The default. */
    Workers,

    /** The thread of each connection's loop: no hop, and a handler that blocks holds up every connection of that loop. */
    ConnectionLoop,
}

/** Where one connection's handlers run: on a lane of [pool]. */
internal sealed class HandlerHome(
    val pool: HandlerPool,
) {
    class Workers(
        pool: HandlerPool,
    ) : HandlerHome(pool)

    /** [pool] is the one the connection's loop runs, and the handlers share the connection's one lane there. */
    class ConnectionLoop(
        pool: HandlerPool,
    ) : HandlerHome(pool)
}

/**
 * A loop's side of application code: the [outbox] through which its passes ready lanes of any pool, and the pool of lanes
 * its own thread runs, made by the first connection that asks for one. [wake] makes the loop run another pass.
 */
internal class LoopHandlers(
    wake: Runnable,
    name: String,
    stallBound: Duration,
) {
    val outbox = HandlerOutbox()
    private val own = PoolSlot(HandlerThreads.OnLoop(wake), name, stallBound)

    /** Any thread: the pool this loop's thread runs, made under [contain] by the first caller; a stopped one once the loop stopped. */
    fun pool(contain: (Runnable) -> Caught): HandlerPool = own.pool(contain)

    /** Any thread: a lane for [connection] that this loop's thread runs. One connection has one: its steps run one at a time. */
    fun lane(
        connection: QuicSessionId,
        contain: (Runnable) -> Caught,
    ): HandlerLane = pool(contain).lane(outbox, connection)

    /**
     * The loop's thread, or any before it ran, as it stops: a step waiting in one of its lanes, and every step that comes,
     * runs on the default dispatcher from now on, a connection's still one at a time.
     */
    fun stopped() = own.stop()
}
