@file:OptIn(ExperimentalSansIoApi::class)

package com.ditchoom.http.client

import com.ditchoom.http.NeitherConnected
import com.ditchoom.http.Origin
import com.ditchoom.outcome.Failure
import com.ditchoom.sansio.Clock
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.Nanos
import com.ditchoom.sansio.after
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.selects.select
import kotlin.concurrent.atomics.AtomicReference
import kotlin.time.Duration
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes

/** What the client knows of HTTP/3 to one origin. */
internal sealed interface KnownOfHttp3 {
    /** Nothing, or that it works: it is tried first. */
    object GoFirst : KnownOfHttp3

    /** It lost [times] times in a row (no answer to QUIC, or later than TCP): calls go over TCP at once, and it is tried again after [until]. */
    class Lost(
        val times: Int,
        val until: Nanos,
    ) : KnownOfHttp3
}

/**
 * What the client learned of HTTP/3 to its origins, for the client's life: an origin whose connections all ended is still remembered here. At
 * most [MOST] origins that lost; past that it starts over, and the next call to each finds out again.
 */
internal class Http3Memory {
    private val lost = AtomicReference<Map<Origin, KnownOfHttp3.Lost>>(emptyMap())

    fun of(origin: Origin): KnownOfHttp3 = lost.load()[origin] ?: KnownOfHttp3.GoFirst

    fun won(origin: Origin) = change { it - origin }

    fun lost(
        origin: Origin,
        now: Nanos,
    ) = change { before ->
        val times = (before[origin]?.times ?: 0) + 1
        val kept = if (before.size >= MOST && origin !in before) emptyMap() else before
        kept + (origin to KnownOfHttp3.Lost(times, now.after(pause(times))))
    }

    private inline fun change(next: (Map<Origin, KnownOfHttp3.Lost>) -> Map<Origin, KnownOfHttp3.Lost>) {
        while (true) {
            val before = lost.load()
            if (lost.compareAndSet(before, next(before))) return
        }
    }

    private companion object {
        const val MOST = 1_024

        /** A minute after the first loss, twice as long after each next one, an hour at most: a phone that leaves a network that drops UDP gets HTTP/3 back. */
        fun pause(times: Int): Duration = (1.minutes * (1 shl (times - 1).coerceAtMost(DOUBLINGS))).coerceAtMost(1.hours)

        const val DOUBLINGS = 6
    }
}

/** Which connection a race left the origin with. */
internal sealed interface RaceEnd {
    object Http3 : RaceEnd

    /** A TCP connection is up, HTTP/2 or HTTP/1.1. */
    object Tcp : RaceEnd

    object Closed : RaceEnd

    /** For one call: it waited as long as [PoolLimits.wait] allows. The race goes on. */
    object TooSlow : RaceEnd

    /** Within the race: one of the two failed, the other goes on. */
    object OneFailed : RaceEnd

    /** Neither came up: [why] names both. */
    class Neither(
        val why: Failure,
    ) : RaceEnd
}

/**
 * HTTP/3 first, and TCP a moment later: QUIC dials alone for [HEAD_START]; if it is not up by then TCP dials too, at once if QUIC failed. The
 * first connection that is up is the origin's, and the other dial is given up. Every call that comes meanwhile waits for the one race.
 */
internal class Http3Race(
    private val origin: Origin,
    private val quic: SharedSeat,
    /** Brings a TCP connection up, or says why not. */
    private val tcp: suspend () -> Came,
    /** Gives the TCP dial up. */
    private val giveUpTcp: () -> Unit,
    /** Held while the race runs: the calls that wait for it may leave. */
    private val site: Held,
    private val memory: Http3Memory,
    private val makings: Makings,
) {
    private sealed interface Now {
        object None : Now

        class Running : Now {
            val end = CompletableDeferred<RaceEnd>()
        }
    }

    private val clock: Clock = makings.dials.clock
    private val now = AtomicReference<Now>(Now.None)

    /** Whether calls go over TCP without asking QUIC now: it lost, not long ago. */
    fun isOff(): Boolean = isOff(memory.of(origin))

    private fun isOff(known: KnownOfHttp3): Boolean = known is KnownOfHttp3.Lost && clock.now().raw < known.until.raw

    /** The end of the race under way, or of one begun here. */
    suspend fun run(): RaceEnd {
        while (true) {
            when (val at = now.load()) {
                is Now.Running -> return at.end.await()
                Now.None -> {
                    val next = Now.Running()
                    if (now.compareAndSet(at, next)) {
                        begin(next)
                        return next.end.await()
                    }
                }
            }
        }
    }

    private fun begin(race: Now.Running) {
        site.holdMore()
        // It always runs, even when the client is over by now: it is what says that the race is.
        makings.scope.launch(start = CoroutineStart.ATOMIC) {
            var end: RaceEnd = RaceEnd.Closed
            try {
                end = coroutineScope { decide(async { quic.dialled() }, async(start = CoroutineStart.LAZY) { tcp() }) }
            } finally {
                now.compareAndSet(race, Now.None).let { }
                race.end.complete(end)
                site.release()
            }
        }
        if (makings.state.isClosed) race.end.complete(RaceEnd.Closed).let { }
    }

    private suspend fun decide(
        http3: Deferred<Came>,
        overTcp: Deferred<Came>,
    ): RaceEnd {
        val early = soon(http3)
        if (early === Came.Up) return http3Won(overTcp)
        overTcp.start()
        val quicStillDials = early === Came.NotYet
        // Either may be first; a failure of one waits for the other.
        val first =
            select<RaceEnd> {
                if (quicStillDials) http3.onAwait { if (it === Came.Up) RaceEnd.Http3 else RaceEnd.OneFailed }
                overTcp.onAwait { if (isUp(it)) RaceEnd.Tcp else RaceEnd.OneFailed }
            }
        val end =
            when (first) {
                RaceEnd.Http3 -> return http3Won(overTcp)
                RaceEnd.Tcp -> RaceEnd.Tcp
                else -> lastOne(http3, overTcp)
            }
        if (end === RaceEnd.Http3) return http3Won(overTcp)
        if (end === RaceEnd.Tcp) {
            memory.lost(origin, clock.now())
            quic.giveUp()
        }
        http3.cancelAndJoin()
        return end
    }

    /** One failed first: what the other comes to. */
    private suspend fun lastOne(
        http3: Deferred<Came>,
        overTcp: Deferred<Came>,
    ): RaceEnd {
        val fromTcp = overTcp.await()
        if (isUp(fromTcp)) return RaceEnd.Tcp
        val fromQuic = http3.await()
        return when {
            fromQuic === Came.Up -> RaceEnd.Http3
            fromTcp is Came.Failed && fromQuic is Came.Failed -> RaceEnd.Neither(NeitherConnected(fromQuic.why, fromTcp.why))
            fromTcp is Came.Failed -> RaceEnd.Neither(fromTcp.why)
            else -> RaceEnd.Closed
        }
    }

    private suspend fun http3Won(overTcp: Deferred<Came>): RaceEnd {
        memory.won(origin)
        if (overTcp.isActive) giveUpTcp()
        overTcp.cancelAndJoin()
        return RaceEnd.Http3
    }

    /** What QUIC came to within its head start; [Came.NotYet] when it is still dialling. */
    private suspend fun soon(http3: Deferred<Came>): Came {
        val over = CompletableDeferred<Came>()
        // The client's own, not a child of the race: a clock may resume a cancelled sleeper only when its time comes.
        val sleeper =
            makings.scope.launch {
                clock.sleepUntil(clock.now().after(HEAD_START))
                over.complete(Came.NotYet)
            }
        return select {
            http3.onAwait { it }
            over.onAwait { it }
        }.also { sleeper.cancel() }
    }

    private fun isUp(came: Came): Boolean = came === Came.Up || came === Came.Http11

    companion object {
        /** The delay between connection attempts that RFC 8305 section 5 recommends. */
        val HEAD_START: Duration = 250.milliseconds
    }
}
