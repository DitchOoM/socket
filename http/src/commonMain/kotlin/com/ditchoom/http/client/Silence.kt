@file:OptIn(ExperimentalSansIoApi::class, InternalIoApi::class)

package com.ditchoom.http.client

import com.ditchoom.http.ExperimentalHttpApi
import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.pipe.ReadTurns
import com.ditchoom.sansio.Clock
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.Nanos
import com.ditchoom.sansio.OneShot
import kotlinx.coroutines.CoroutineScope
import kotlin.concurrent.atomics.AtomicInt
import kotlin.concurrent.atomics.AtomicLong
import kotlin.concurrent.atomics.AtomicReference
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/**
 * How long a call may see no progress before the client gives up on it. Silence, not total time: a call waits for the response head, for the
 * next piece of the response content, and for the server to take more of the request content, and every byte of THIS call that moves
 * restarts the wait (on HTTP/2 and HTTP/3 other calls' traffic, pings and a frame header that is not whole do not). Time in which the
 * application itself does not read, or does not give the next piece of its request, does not count. Neither does time in which the answers
 * it does not read keep the server from sending on the connection at all, for no call on it: on HTTP/3 when they fill the connection's
 * window, on HTTP/2 only when they fill the memory the owner allows one (`TransportConfig.heldBytes`, lowered), on HTTP/1.1 when the call's own does
 * while its request still goes out. It goes on once some of them
 * is read, and a call's silence is what adds up. The end is `HttpResult.NoResponse` of [com.ditchoom.http.Silent] (or, for content
 * already begun, an incomplete one ending in `End.Lost(LossKind.CallSilent)`); HTTP/1.1 ends the connection, HTTP/2 and HTTP/3 reset only the
 * stream. After an upgrade or a CONNECT the protocol that took over sets its own.
 *
 * The clock starts when the request has its stream (HTTP/1.1: its connection), not before: a call that waits for a free connection, for the
 * dial or for a stream another call has was never sent, and no server is silent about it. Those waits are bounded by
 * [PoolLimits.wait], [ConnectLimit] and the application's own `withTimeout`. One wait before the stream is the server's: on HTTP/2 and HTTP/3,
 * when no call has a stream of the connection and the server allows none all the same. After the limit such a call is
 * `NotSent(Busy(HttpBusy.Streams))`: nothing of it was sent.
 *
 * An HTTP/3 server that stops the request's content (STOP_SENDING) still owes the answer, whatever its code, unless it says that the request
 * was not processed: the wait for it counts from the stop, as the client meets it at its next write, and goes silent as
 * [com.ditchoom.http.SilentWait.HeadAfterStop].
 */
@ExperimentalHttpApi
public sealed interface Silence {
    /**
     * No limit: a call waits for as long as the peer and the application do. One whose content the server stopped and that hears nothing
     * more ends with its caller (`withTimeout`) or with its connection.
     */
    public object Off : Silence {
        override fun toString(): String = "Silence.Off"
    }

    /** A call ends after [limit] without progress. */
    public class After private constructor(
        public val limit: Duration,
    ) : Silence {
        override fun equals(other: Any?): Boolean = other is After && other.limit == limit

        override fun hashCode(): Int = limit.hashCode()

        override fun toString(): String = "Silence.After($limit)"

        public companion object {
            /**
             * A silence limit of [limit].
             *
             * @throws HttpSettingOutOfRange when it is zero or below; [Off] switches the limit off.
             */
            public fun of(limit: Duration): After {
                if (!limit.isPositive() || limit == Duration.INFINITE) {
                    throw HttpSettingOutOfRange("Silence.After", "$limit", "more than 0s and finite; Silence.Off for none")
                }
                return After(limit)
            }
        }
    }

    public companion object {
        /** 10 seconds without progress, as OkHttp's read and write timeouts. */
        public val Default: Silence = After.of(10.seconds)
    }
}

/**
 * How long connecting to an origin may take, as the HTTP client sees it; the same default as OkHttp's connect timeout. The limit covers one
 * attempt to one address, TLS handshake included (stricter than OkHttp, where the handshake runs under the read timeout); QUIC races its
 * addresses (RFC 8305), so there one limit covers the race. Precedence: [HttpSettings.withConnect], else the owner's
 * `TransportConfig.withConnectTimeout` when the app set it, else 10 seconds. Plain TCP, TLS and QUIC connections made outside the HTTP
 * client keep the transport's 15 seconds.
 */
@ExperimentalHttpApi
public sealed interface ConnectLimit {
    /** 10 seconds, unless the app set the connect timeout of its `TransportConfig`. */
    public object Default : ConnectLimit {
        override fun toString(): String = "ConnectLimit.Default"
    }

    /** [limit], whatever the `TransportConfig` says. */
    public class After private constructor(
        public val limit: Duration,
    ) : ConnectLimit {
        override fun equals(other: Any?): Boolean = other is After && other.limit == limit

        override fun hashCode(): Int = limit.hashCode()

        override fun toString(): String = "ConnectLimit.After($limit)"

        public companion object {
            /** @throws HttpSettingOutOfRange when [limit] is zero or below, or infinite. */
            public fun of(limit: Duration): After {
                if (!limit.isPositive() || limit == Duration.INFINITE) {
                    throw HttpSettingOutOfRange("ConnectLimit.After", "$limit", "more than 0s and finite")
                }
                return After(limit)
            }
        }
    }
}

/** [config] with the connect timeout the HTTP client dials with: the app's own, else the limit's, else 10 seconds. */
@OptIn(com.ditchoom.transport.InternalSocketApi::class)
internal fun ConnectLimit.applyTo(config: com.ditchoom.transport.TransportConfig): com.ditchoom.transport.TransportConfig =
    when (this) {
        is ConnectLimit.After -> config.withConnectTimeout(limit)
        ConnectLimit.Default -> config.withConnectTimeout(config.connectTimeoutOr(10.seconds))
    }

/** The limit of [this] in nanoseconds; 0 for none. */
internal fun Silence.nanos(): Long =
    when (this) {
        Silence.Off -> 0L
        is Silence.After -> limit.inWholeNanoseconds.coerceAtLeast(1L)
    }

/** What an attempt of a call waits for. Each says in [Reception.silenceDue] whether a clock runs in it. */
internal sealed interface Wait {
    object Nothing : Wait

    /** The application's next piece of the request. */
    object App : Wait

    /**
     * A stream of a connection it shares. No clock runs while another call has one, which ends one day. With none, only the server can end the
     * wait, by allowing a stream: that is its silence, though nothing was sent.
     */
    object Stream : Wait

    /** The network, to take what there is of the request. */
    object Upload : Wait

    object Head : Wait

    /** Content that is read whole. */
    object Content : Wait

    /** Content that a block reads: the server's silence only while a read waits ([BlockTurns]). */
    object BlocksRead : Wait
}

/**
 * The time in which a call's waits are the server's: it stands still while this side holds the server back ([com.ditchoom.http.ClientConnection.peersTime]).
 * The stamps of a call's waits are in it, so the parts of a wait in which the server had room add up.
 */
internal interface ServersTurn {
    fun serversTime(now: Long): Long

    /** The latest time, of the server's, at which something other than the server was the reason that nothing came, for what was [asked] of it then. */
    fun since(asked: Long): Long
}

/**
 * How long the server let the reads of a block wait: the clock begins with a read that finds nothing and stops as the reader has a piece. A
 * read that gave up (its deadline, a cancel) leaves its time to the next one, so a block that asks again and again meets the limit too.
 */
internal class BlockTurns(
    private val watch: SilenceWatch,
    private val servers: ServersTurn,
) : ReadTurns {
    private sealed interface Turn {
        object Blocks : Turn

        object Servers : Turn
    }

    private val turn = AtomicReference<Turn>(Turn.Blocks)
    private val since = AtomicLong(0)
    private var limit = 0L

    // The reader's own: how long the reads that gave up had waited since the last piece.
    private var waited = 0L

    val isServers: Boolean get() = turn.load() === Turn.Servers

    /** Since when, in the server's time, it lets the block wait, less what the block was away for. Only while it [isServers]. */
    val asked: Long get() = since.load()

    /** Another content, before its block has it: silent after [limit] nanoseconds. */
    fun begin(limit: Long) {
        this.limit = limit
        waited = 0
        turn.store(Turn.Blocks)
    }

    override fun waits() {
        if (isServers) return
        val now = watch.now()
        since.store(servers.serversTime(now) - waited)
        turn.store(Turn.Servers)
        watch.arm((now - waited).afterNanos(limit))
    }

    override fun took() {
        waited = 0
        if (isServers) turn.store(Turn.Blocks)
    }

    override fun gaveUp() {
        if (!isServers) return
        val now = watch.now()
        waited = maxOf(0L, servers.serversTime(now) - servers.since(since.load()))
        turn.store(Turn.Blocks)
    }
}

/**
 * The silence of every call of a client, watched by one timer: calls that are in a wait register in a slot, a progress is a store into the
 * call (never a timer), and the timer is armed for the earliest deadline and, when it fires, looks at each call once and arms again for the
 * next. A second call on a warm connection allocates nothing here: its slot is taken and the armed timer is already earlier.
 */
internal class SilenceWatch(
    private val clock: Clock,
    private val scope: CoroutineScope,
) {
    private val slots = AtomicReference(Array(INITIAL) { AtomicReference<Any>(Free) })
    private val armedFor = AtomicLong(NEVER)
    private val shot = AtomicReference(OneShot.None)
    private val busy = AtomicInt(0)

    fun now(): Long = clock.now().raw

    /** Puts [r] among the calls watched; the index it is found at. */
    fun add(r: Reception): Int {
        while (true) {
            val all = slots.load()
            for (i in all.indices) if (all[i].compareAndSet(Free, r)) return i
            grow(all)
        }
    }

    private fun grow(all: Array<AtomicReference<Any>>) {
        val bigger = Array(all.size * 2) { if (it < all.size) all[it] else AtomicReference<Any>(Free) }
        slots.compareAndSet(all, bigger).let { }
    }

    fun remove(
        r: Reception,
        at: Int,
    ) {
        val all = slots.load()
        if (at in all.indices) all[at].compareAndSet(r, Free).let { }
    }

    /**
     * Arms the timer for [at] (a reading of [now]) unless it is armed for earlier. The clock is asked to wake outside the lock: a clock
     * may run the wake inside that very call (a time already reached), and a wake takes the lock.
     */
    fun arm(at: Long) {
        if (at >= armedFor.load()) return
        val old: OneShot
        lock()
        try {
            if (at >= armedFor.load()) return
            old = shot.load()
            shot.store(OneShot.None)
            armedFor.store(at)
        } finally {
            busy.store(0)
        }
        old.cancel()
        val made = clock.wakeAt(Nanos(at), scope.coroutineContext) { fired(at) }
        lock()
        try {
            // still the timer asked for: keep it. Already fired or replaced: nothing waits on it.
            if (armedFor.load() == at && shot.load() === OneShot.None) {
                shot.store(made)
                return
            }
        } finally {
            busy.store(0)
        }
        made.cancel()
    }

    private fun lock() {
        while (!busy.compareAndSet(0, 1)) Unit
    }

    private fun fired(at: Long) {
        lock()
        try {
            if (armedFor.load() != at) return
            armedFor.store(NEVER)
            shot.store(OneShot.None)
        } finally {
            busy.store(0)
        }
        val now = now()
        var next = NEVER
        val all = slots.load()
        for (i in all.indices) {
            val r = all[i].load()
            if (r !is Reception) continue
            val due = r.silenceDue(now)
            if (due < next) next = due
        }
        if (next != NEVER) arm(next)
    }

    companion object {
        /** An empty slot. */
        private val Free = Any()

        const val NEVER = Long.MAX_VALUE
        private const val INITIAL = 32
    }
}

internal fun Long.afterNanos(wait: Long): Long = if (this > Long.MAX_VALUE - wait) Long.MAX_VALUE - 1 else this + wait
