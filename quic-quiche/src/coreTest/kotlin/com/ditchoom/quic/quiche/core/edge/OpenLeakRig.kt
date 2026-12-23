@file:OptIn(ExperimentalAtomicApi::class, InternalSocketApi::class)

package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.outcome.Failure
import com.ditchoom.quic.IdleTimeout
import com.ditchoom.quic.IncomingStreams
import com.ditchoom.quic.QuicIncomingStream
import com.ditchoom.quic.QuicOptions
import com.ditchoom.quic.QuicStream
import com.ditchoom.quic.QuicStreamLimit
import com.ditchoom.quic.handleStreams
import com.ditchoom.quic.quiche.QuicByteStream
import com.ditchoom.quic.quiche.core.conn.LoopMemory
import com.ditchoom.testkit.flight.recordedBlocking
import com.ditchoom.transport.InternalSocketApi
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.test.fail
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/**
 * What the server does with a stream it is handed: a public stream (both directions, or the receiving one alone), or the
 * byte stream of the legacy shape, which is read with the deprecated `read()` whose buffers the caller frees.
 */
internal sealed interface OpenServing {
    class Public(
        val handle: suspend OpenRun.(QuicIncomingStream) -> Unit,
    ) : OpenServing

    class Legacy(
        val handle: suspend OpenRun.(QuicByteStream) -> Unit,
    ) : OpenServing
}

/**
 * One way a stream ends, run on a connection that stays open: [opener] makes and uses the client's stream number i, and
 * [acceptor] is what the server does with each stream it is handed ([clientAcceptor] likewise for the streams the server
 * opens). What the ends do with their streams is the ending; nothing here closes a stream for them.
 */
internal class OpenEnding(
    val name: String,
    val acceptor: OpenServing,
    val opener: suspend OpenRun.(Int) -> Unit,
    val clientAcceptor: (suspend OpenRun.(QuicIncomingStream) -> Unit)? = null,
    /** How many streams may be open at once on one end. */
    val concurrency: Int = CONCURRENCY,
    /** Streams a stream's peer may have open at once on either end. */
    val limit: UInt = 1_000u,
    val options: (QuicOptions) -> QuicOptions = { it },
    /** What an end holds beyond an idle connection's once every stream ended. */
    val allowance: OpenLevel = OpenLevel.Settled,
)

/**
 * What pruning leaves of the reads handed their caller bytes. The connection's list is pruned as the next read is handed some, from its
 * front, so with streams in flight one read still in hand holds any number behind it: that number says nothing. Once every stream has
 * ended, [settle] runs one more, whose read prunes the list down to itself; what is left past this is a read nobody lets go.
 */
internal const val HANDED_BOUND = 2

/** A finished plain-form stream stays listed until the next stream opens. */
internal const val PLAIN_BOUND = 4 * 16

/** Streams of one ending in flight together; what the ends hold for them is bounded by it. */
internal const val CONCURRENCY = 16

/** The server's accepted connection and the client's, both public, and what the streams of a run noted. */
internal class OpenRun(
    val clientCore: CoreConnection,
    val client: CoreQuicConnection,
    private val serverCore: CompletableDeferred<CoreConnection>,
    val clientBuffers: OpenLiveFactory,
    val serverBuffers: OpenLiveFactory,
    val ending: OpenEnding,
) {
    private val noted = AtomicReference<Map<String, Int>>(emptyMap())
    private val rendezvous = AtomicReference<Map<Long, CompletableDeferred<Unit>>>(emptyMap())
    private val served = CompletableDeferred<CoreQuicConnection>()
    private val kept = AtomicReference<List<QuicStream>>(emptyList())

    /** A stream a test holds on to, to end it later. */
    fun keep(stream: QuicStream) {
        while (true) {
            val seen = kept.load()
            if (kept.compareAndSet(seen, seen + stream)) return
        }
    }

    fun kept(): List<QuicStream> = kept.load()

    /** The server's accepted connection, as its handlers see it. */
    suspend fun server(): CoreQuicConnection = served.await()

    suspend fun serverCore(): CoreConnection = serverCore.await()

    internal fun serving(connection: CoreQuicConnection) {
        served.complete(connection)
    }

    /** Counts what a stream saw, by [what], for the report: each ending's outcomes, not its assertions. */
    fun note(what: String) {
        while (true) {
            val seen = noted.load()
            if (noted.compareAndSet(seen, seen + (what to ((seen[what] ?: 0) + 1)))) return
        }
    }

    /** Counts [what] and the way [why] failed. */
    fun note(
        what: String,
        why: Failure,
    ) = note("$what: $why")

    fun notes(): String =
        noted
            .load()
            .entries
            .sortedBy { it.key }
            .joinToString("; ") { "${it.key} x${it.value}" }

    /** The point both ends of stream [id] meet at: whoever asks first makes it. */
    fun meeting(id: Long): CompletableDeferred<Unit> {
        while (true) {
            val seen = rendezvous.load()
            seen[id]?.let { return it }
            val made = CompletableDeferred<Unit>()
            if (rendezvous.compareAndSet(seen, seen + (id to made))) return made
        }
    }

    /** Runs streams number [from] until [until], at most [OpenEnding.concurrency] at once; an opener's failure is the run's. */
    suspend fun drive(
        from: Int,
        until: Int,
    ) {
        val gate = Semaphore(ending.concurrency)
        coroutineScope {
            for (i in from until until) {
                gate.acquire()
                launch {
                    try {
                        ending.opener(this@OpenRun, i)
                    } finally {
                        gate.release()
                    }
                }
            }
        }
    }

    /** Both ends' holds right now, and the process's leases; null for an end that has ended. */
    suspend fun held(): OpenSnapshot {
        val server = serverCore()
        return OpenSnapshot(
            client = clientCore.heldBy(clientBuffers, client.plainListed()),
            server = server.heldBy(serverBuffers),
            leased = OpenLeased.now(),
        )
    }
}

/** Both ends and the process, read together. */
internal class OpenSnapshot(
    val client: OpenHeld?,
    val server: OpenHeld?,
    val leased: OpenLeased,
) {
    override fun toString(): String = "client: $client\n  server: $server\n  process: $leased"
}

/**
 * The counts a connection holds with no stream, and what a run may add to them: a fixed number that does not grow with
 * the streams the run makes.
 */
internal class OpenLevel(
    val streams: Int,
    val parked: Int,
    val handed: Int,
    val reads: Int,
    val chunks: Int,
    val other: Int,
    val plain: Int,
) {
    override fun toString(): String = "streams+$streams parked+$parked handed+$handed reads+$reads chunks+$chunks other+$other plain+$plain"

    companion object {
        /** Every stream ended: nothing is live or parked; the connection keeps one idle read buffer and what lazy pruning leaves. */
        val Settled =
            OpenLevel(
                streams = 0,
                parked = 0,
                handed = HANDED_BOUND,
                reads = 1,
                chunks = 0,
                // The connection's own pools warm up by a few; a buffer kept per stream is far past this after fifty.
                other = 8,
                plain = PLAIN_BOUND,
            )
    }
}

/** Whether [this] is within [base] plus [level], count by count. */
internal fun OpenHeld.within(
    base: OpenHeld,
    level: OpenLevel,
): Boolean = handed <= base.handed + level.handed && withinButHanded(base, level)

/** [within], whatever reads handed their caller bytes the list still names: nothing prunes it until the next read. */
internal fun OpenHeld.withinButHanded(
    base: OpenHeld,
    level: OpenLevel,
): Boolean =
    streams <= base.streams + level.streams &&
        parked <= base.parked + level.parked &&
        reads <= base.reads + level.reads &&
        chunks <= base.chunks + level.chunks &&
        datagrams <= base.datagrams + LoopMemory.COPY_CAP &&
        other <= base.other + level.other &&
        (plain < 0 || plain <= base.plain + level.plain)

/**
 * The lease table never removes a slot: it holds as many as the most blocks that ever ran at once on one of its 16 stripes,
 * doubled, so it rises with the streams in flight and stops. A lease that never ended takes a slot for good, one per stream.
 */
private const val LEASE_SLOT_GROWTH = 256

private const val LEASE_SLOTS_MAX = 1024

private val SETTLE_WITHIN = 5.seconds

/** The number of the stream that prunes the handed lists. */
private const val PRUNES = -1

/**
 * Waits, on the wall clock and by condition, until both ends of [run] hold no more than an idle connection plus
 * [OpenEnding.allowance], and returns what they held then. A deadline that passes fails with every count and each stream
 * the tables still hold.
 */
internal suspend fun OpenRun.settle(
    stage: String,
    idle: OpenSnapshot,
    level: OpenLevel = ending.allowance,
    earlier: OpenSnapshot? = null,
    /** How long the counts have to settle: a caller that holds them off by hand, from a run that has settled, needs no more than a look. */
    window: Duration = SETTLE_WITHIN,
): OpenSnapshot {
    var last = idle
    var within = false
    val settled =
        waitFor(window) {
            val now = held()
            // An end that ended is not a reading: the last one that was open is what the failure shows.
            if (now.client != null && now.server != null) last = now
            within = now.within(idle, level) { base, to -> within(base, to) }
            // All but the handed lists settled: one more stream's reads prune them, and the next look counts what is left.
            if (!within && now.within(idle, level) { base, to -> withinButHanded(base, to) }) ending.opener(this, PRUNES)
            within && (earlier == null || now.growthFrom(earlier) == null)
        }
    // What only grew since [earlier] is the caller's to report, with both stages' counts.
    if (!settled && !within) {
        fail(
            "${ending.name}: still holding after $stage, ${window.inWholeMilliseconds} ms on:\n  idle:   $idle\n  now:\n  $last\n  allowed: $level\n  noted: ${notes()}",
        )
    }
    return last
}

private inline fun OpenSnapshot.within(
    idle: OpenSnapshot,
    level: OpenLevel,
    end: OpenHeld.(OpenHeld, OpenLevel) -> Boolean,
): Boolean {
    val c = client
    val s = server
    val ic = idle.client
    val i = idle.server
    if (c == null || s == null || ic == null || i == null) return false
    return c.end(ic, level) && s.end(i, level) && leased.open <= idle.leased.open
}

/**
 * Runs [ending] on one open connection pair: a warm-up, then [each] streams, then [each] more, waiting after each stage until
 * the counts settle by a condition with a deadline. Both ends must hold no more than an idle connection plus
 * [OpenEnding.allowance] after every stage, and the second stage may not leave either end holding more than the first did.
 */
internal fun runOpen(
    ending: OpenEnding,
    each: Int = STREAMS_EACH,
    after: suspend OpenRun.(OpenSnapshot) -> Unit = {},
) = recordedBlocking {
    openPair(ending) { run, idle ->
        run.drive(0, WARM_UP)
        val warm = run.settle("a warm-up of $WARM_UP streams", idle)
        run.drive(WARM_UP, WARM_UP + each)
        val first = run.settle("$each streams", idle)
        run.drive(WARM_UP + each, WARM_UP + 2 * each)
        // A server handler may still be in its last read, with a buffer in hand, after its stream left the table.
        val second = run.settle("${2 * each} streams", idle, earlier = first)
        val grew = second.growthFrom(first)
        if (grew != null) {
            fail(
                "${ending.name}: what an end holds grew between $each and ${2 * each} streams: $grew\n" +
                    "  warm-up: $warm\n  after $each: $first\n  after ${2 * each}: $second\n  noted: ${run.notes()}",
            )
        }
        println("OPEN-LEAK ${ending.name}: idle=[$idle] after ${2 * each}=[$second] noted: ${run.notes()}")
        run.after(second)
    }
}

/** Streams in each of the two timed stages of a run. */
internal const val STREAMS_EACH = 1_000

/** Streams a run makes before its first reading. */
internal const val WARM_UP = 50

private fun OpenSnapshot.growthFrom(earlier: OpenSnapshot): String? {
    val c = client
    val s = server
    val ec = earlier.client
    val es = earlier.server
    if (c == null || s == null || ec == null || es == null) return "an end ended"
    val grown = ArrayList<String>()
    c.grewFrom(ec)?.let { grown += "client $it" }
    s.grewFrom(es)?.let { grown += "server $it" }
    if (leased.open > earlier.leased.open) grown += "open leases ${leased.open} > ${earlier.leased.open}"
    if (leased.slots >
        earlier.leased.slots + LEASE_SLOT_GROWTH
    ) {
        grown += "lease slots ${leased.slots} > ${earlier.leased.slots} + $LEASE_SLOT_GROWTH"
    }
    if (leased.slots > LEASE_SLOTS_MAX) grown += "lease slots ${leased.slots} > $LEASE_SLOTS_MAX"
    return if (grown.isEmpty()) null else grown.joinToString("; ")
}

/**
 * An open client and server connection with [ending]'s acceptors running, handed to [body] with what an idle pair holds.
 * Both connections close afterwards.
 */
internal suspend fun openPair(
    ending: OpenEnding,
    body: suspend CoroutineScope.(OpenRun, OpenSnapshot) -> Unit,
) {
    val serverBuffers = OpenLiveFactory()
    val clientBuffers = OpenLiveFactory()
    val serverCore = CompletableDeferred<CoreConnection>()
    val limits = IncomingStreams.Accept(QuicStreamLimit(ending.limit), QuicStreamLimit(ending.limit))
    val options =
        ending.options(
            coreTestOptions
                .withIncomingStreams(
                    limits,
                ).withIdleTimeout((IdleTimeout.After.of(60.seconds) as IdleTimeout.After.Made.Ok).timeout),
        )
    val runs = CompletableDeferred<OpenRun>()
    val loops =
        com.ditchoom.quic.quiche.core.loop
            .LoopSet(1, stack = com.ditchoom.quic.quiche.core.testing.testNetStack)
    try {
        withCoreServer(options = options, factory = serverBuffers, onConnection = { core ->
            serverCore.complete(core)
            val run = runs.await()
            when (val acceptor = ending.acceptor) {
                is OpenServing.Public -> {
                    val public = core.public()
                    run.serving(public)
                    public.handleStreams { acceptor.handle(run, this) }
                }
                is OpenServing.Legacy ->
                    core.streams().collect { stream ->
                        launch {
                            try {
                                acceptor.handle(run, stream)
                            } catch (closed: com.ditchoom.quic.QuicCloseException) {
                                Unit
                            }
                        }
                    }
            }
        }) { server ->
            val client = connectCore(server.port, loops = loops, factory = clientBuffers, options = options)
            val run = OpenRun(client.connection, client.connection.public(), serverCore, clientBuffers, serverBuffers, ending)
            runs.complete(run)
            val handling =
                ending.clientAcceptor?.let { handle ->
                    launch {
                        try {
                            run.client.handleStreams { handle(run, this) }
                        } catch (closed: com.ditchoom.quic.QuicCloseException) {
                            Unit
                        }
                    }
                }
            // The server's connection is accepted once the client's handshake completed; it is idle once its table is read.
            val idle = run.settleIdle()
            try {
                body(run, idle)
            } finally {
                run.client.close()
                handling?.cancel()
            }
        }
    } finally {
        loops.close()
    }
}

/** What a connection pair holds with no stream open: the first reading that finds both ends. */
private suspend fun OpenRun.settleIdle(): OpenSnapshot {
    var seen = held()
    waitFor(SETTLE_WITHIN) {
        seen = held()
        seen.client != null && seen.server != null
    }
    return seen
}
