@file:OptIn(
    com.ditchoom.io.InternalIoApi::class,
    EngineApi::class,
    ExperimentalSansIoApi::class,
    InternalSocketApi::class,
    InternalHttpApi::class,
)

package com.ditchoom.http.client

import com.ditchoom.http.ClientConnection
import com.ditchoom.http.ClientConnector
import com.ditchoom.http.HttpVersion
import com.ditchoom.http.HttpWatch
import com.ditchoom.http.InternalHttpApi
import com.ditchoom.http.NotProcessed
import com.ditchoom.http.Origin
import com.ditchoom.http.TlsDemand
import com.ditchoom.http.TlsNotPossible
import com.ditchoom.http.Unsupported
import com.ditchoom.http.VersionNotSpoken
import com.ditchoom.http.Versions
import com.ditchoom.http.h2.client.raw
import com.ditchoom.io.Deadline
import com.ditchoom.io.Droppable
import com.ditchoom.io.HoldsNothing
import com.ditchoom.io.within
import com.ditchoom.outcome.EndCode
import com.ditchoom.outcome.Failure
import com.ditchoom.outcome.Outcome
import com.ditchoom.sansio.CloseAsker
import com.ditchoom.sansio.EngineApi
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.RecordsRealBytes
import com.ditchoom.sansio.Replaying
import com.ditchoom.sansio.Transport
import com.ditchoom.sansio.Watch
import com.ditchoom.transport.InternalSocketApi
import com.ditchoom.transport.LinkNames
import com.ditchoom.transport.tls.ApplicationProtocol
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlin.time.Duration

/** What a client's connections are made with, the same for every origin. */
@OptIn(RecordsRealBytes::class)
internal class Makings(
    val dials: Dials,
    val settings: HttpSettings,
    val state: PoolState,
    val scope: CoroutineScope,
) {
    /** How old connections are and how long they were idle, for every pool of the client. */
    val ages = AgeClock(dials.clock, dials.calendar)

    // What the transport's config observes, read once: a connection is named only when somebody watches.
    private val observed: Watch = dials.watch()

    fun watchOf(name: String): HttpWatch =
        when (observed) {
            Watch.Off -> HttpWatch.Off
            is Watch.On -> HttpWatch.of(observed, LinkNames.next(name))
        }

    /** What keeps each connection's inputs: the settings' recorder, stamped on the client's clock, copying into its memory. */
    val replaying: Replaying =
        when (val kept = settings.replay) {
            ReplayKept.Off -> Replaying.Off
            is ReplayKept.In -> Replaying.of(kept.recorder, dials.clock, dials.memory, kept.sent)
        }
}

/** Which of an origin's connections a call goes on. */
private sealed interface Lanes {
    /** A connection of its own from the HTTP/1.1 pool. */
    object Own : Lanes

    /** The origin's one connection of a version that shares. */
    class Shared(
        val seat: SharedSeat,
    ) : Lanes

    /** None the client can make. */
    class Never(
        val why: Failure,
    ) : Lanes
}

/**
 * The connections of one origin, of every version: the HTTP/1.1 pool, and one shared connection for each version that carries calls together
 * (a second one to the same origin is not opened, RFC 9113 section 9.1). Over TLS the first dial tells which it is, and every call that
 * comes meanwhile waits for that dial; what it told holds while the origin has a connection.
 */
internal class Site(
    val origin: Origin,
    private val makings: Makings,
    private val sites: Sites,
) : Held() {
    /** The `Host` of every request to it, made once. */
    val authority: String = origin.authority.text
    private val state = makings.state
    private val learned = Learning()
    private val learns = makings.dials.learns(origin)

    /** The HTTP/1.1 connections. */
    val own = Pool(makings.dials.known(origin, Http1Alpn), makings, ::holdMore, ::release)

    private val picked = SharedSeat(this, makings) { dialPicked(BOTH) }
    private val http2 =
        when (learns) {
            // A server that picks may be asked for HTTP/2 alone, but it is the same one connection.
            is Learns.ByHandshake -> picked
            Learns.ByAssumption -> SharedSeat(this, makings) { dialKnownHttp2() }
        }
    private val http3: Http3Seat = http3Seat()

    private fun http3Seat(): Http3Seat {
        val found =
            makings.settings.connectors.of(
                HttpVersion.Http3,
                makings.state.owner,
                makings.settings.connect.applyTo(makings.state.owner.config),
                makings.settings.tls::of,
            )
        // HTTP/3 has no cleartext form.
        if (found !is Connectors.Found.One || origin !is Origin.Https) return Http3Seat.None
        val seat = SharedSeat(this, makings) { dialThrough(found.connector) }
        return Http3Seat.Is(seat, Http3Race(origin, seat, ::overTcp, picked::giveUp, this, sites.http3, makings))
    }

    /** A TCP connection to the origin, dialled when there is none. */
    private suspend fun overTcp(): Came =
        when {
            isHttp3Alone -> Came.Failed(HTTP3_ALONE)
            learns === Learns.ByAssumption || knowsHttp11() -> Came.Http11
            else -> picked.dialled(CallMeter.Off)
        }

    /** The origin's server is checked as HTTP/3 alone can: no connection over TCP is made to it, or lent. */
    private val isHttp3Alone = origin is Origin.Https && makings.settings.tls.of(origin) is OriginTls.Http3Alone

    private sealed interface Http3Seat {
        object None : Http3Seat

        class Is(
            val seat: SharedSeat,
            val race: Http3Race,
        ) : Http3Seat
    }

    private val seats: List<SharedSeat> =
        (
            listOf(
                picked,
                http2,
            ) + if (http3 is Http3Seat.Is) listOf(http3.seat) else emptyList()
        ).distinct()

    // ── taking a connection ──────────────────────────────────────────────────────────────────────────────────────

    /** Lends [into] a connection without waiting, or says what to do. Allocates nothing for a warm one. */
    fun tryAcquire(
        into: Exchange,
        fresh: Boolean,
    ): Acquired {
        if (state.isClosed) return Acquired.Closed
        if (!hold()) return Acquired.Forgotten
        val got = tryHeld(into, fresh)
        // A call that must wait does so on this one: the first call of an origin is its only holder.
        if (got === Acquired.MustWait) letGo() else release()
        return got
    }

    private fun tryHeld(
        into: Exchange,
        fresh: Boolean,
    ): Acquired {
        when (into.versions) {
            Versions.Auto -> return tryOverTcp(into, fresh)
            Versions.Http3First -> {
                if (http3 !is Http3Seat.Is || wantsHttp11()) return tryOverTcp(into, fresh)
                if (http3.seat.tryTake(into)) return Acquired.Got
                return if (http3.race.isOff()) tryOverTcp(into, fresh) else Acquired.MustWait
            }
            is Versions.Only -> return Acquired.MustWait
        }
    }

    private fun tryOverTcp(
        into: Exchange,
        fresh: Boolean,
    ): Acquired =
        when {
            isHttp3Alone -> Acquired.MustWait
            learns === Learns.ByAssumption || knowsHttp11() -> Acquired.of(own.tryAcquire(into, fresh))
            picked.tryTake(into) -> Acquired.Got
            else -> Acquired.MustWait
        }

    /** As [tryAcquire], waiting for a dial, or for an HTTP/1.1 connection to come free, as long as [PoolLimits.wait] allows. */
    suspend fun acquire(
        into: Exchange,
        fresh: Boolean,
    ): Acquired {
        if (!hold()) return Acquired.Forgotten
        try {
            return acquireHeld(into, fresh)
        } finally {
            release()
        }
    }

    private suspend fun acquireHeld(
        into: Exchange,
        fresh: Boolean,
    ): Acquired {
        val versions = into.versions
        if (versions === Versions.Http3First && http3 is Http3Seat.Is && !wantsHttp11() && !http3.race.isOff()) {
            val got = raced(http3, into)
            // The race left the origin with a TCP connection: nothing of the request left yet.
            if (got !== Acquired.Elsewhere) return got
        }
        return when (val lanes = lanesFor(versions)) {
            Lanes.Own -> Acquired.of(own.acquire(into, fresh))
            is Lanes.Shared -> {
                val got = takeShared(lanes.seat, into)
                if (got === Acquired.Elsewhere) Acquired.of(own.acquire(into, fresh)) else got
            }
            is Lanes.Never -> Acquired.Refused(lanes.why)
        }
    }

    private fun lanesFor(versions: Versions): Lanes =
        if (isHttp3Alone && versions != Versions.Only(HttpVersion.Http3)) Lanes.Never(HTTP3_ALONE) else lanesOf(versions)

    private fun lanesOf(versions: Versions): Lanes =
        when (versions) {
            Versions.Auto, Versions.Http3First ->
                if (learns === Learns.ByAssumption || knowsHttp11()) Lanes.Own else Lanes.Shared(picked)
            is Versions.Only ->
                when (versions.version) {
                    HttpVersion.Http11 -> Lanes.Own
                    HttpVersion.Http2 -> Lanes.Shared(http2)
                    HttpVersion.Http3 -> if (http3 is Http3Seat.Is) Lanes.Shared(http3.seat) else Lanes.Never(Unsupported(versions.version))
                    else -> Lanes.Never(Unsupported(versions.version))
                }
        }

    /** The server said HTTP_1_1_REQUIRED, or H3_VERSION_FALLBACK: HTTP/1.1 from now on, as long as the origin is remembered (see [Learning]). */
    fun http11Only() = learned.demandsHttp11()

    private fun wantsHttp11(): Boolean = learned.wantsHttp11()

    private fun knowsHttp11(): Boolean = learned.speaksHttp11(hasHttp11)

    // Made once: a call that goes on a warm connection asks, and allocates nothing.
    private val hasHttp11: () -> Boolean = own::hasConnections

    /** A place on [seat]'s connection, dialled when there is none; [Acquired.Elsewhere] when the server picked HTTP/1.1 and the call may use it. */
    private suspend fun takeShared(
        seat: SharedSeat,
        into: Exchange,
    ): Acquired {
        repeat(DIALS) {
            if (state.isClosed) return Acquired.Closed
            // Learned from the connection dialled before: the origin wants HTTP/1.1, and a second one would hear the same.
            if (mayUse11(into.versions) && wantsHttp11()) return Acquired.Elsewhere
            if (seat.tryTake(into)) return Acquired.Got
            val call = into.id.raw
            state.waiting.add(call)
            val came =
                try {
                    withinWait { seat.dialled(into.tracking) }
                } finally {
                    state.waiting.remove(call)
                }
            when (came) {
                Came.Up -> if (seat.tryTake(into)) return Acquired.Got
                Came.Http11 -> return if (mayUse11(
                        into.versions,
                    )
                ) {
                    Acquired.Elsewhere
                } else {
                    Acquired.Refused(VersionNotSpoken(HttpVersion.Http2))
                }
                Came.TooSlow -> return Acquired.Busy
                Came.Closed, Came.NotYet -> {
                    state.refused.add(call)
                    return Acquired.Closed
                }
                is Came.Failed -> return Acquired.Refused(came.why)
            }
        }
        // Dialled twice, and each connection was over before the call could go on it.
        return Acquired.Refused(NotProcessed(EndCode.None))
    }

    /** A place on the origin's HTTP/3 connection, or [Acquired.Elsewhere] when TCP was up first. */
    private suspend fun raced(
        http3: Http3Seat.Is,
        into: Exchange,
    ): Acquired {
        repeat(DIALS) {
            if (state.isClosed) return Acquired.Closed
            if (http3.seat.tryTake(into)) return Acquired.Got
            val call = into.id.raw
            into.tracking.waits(CallWord.CONNECTING)
            state.waiting.add(call)
            val end =
                try {
                    raceWithinWait(http3.race)
                } finally {
                    state.waiting.remove(call)
                }
            when (end) {
                RaceEnd.Http3 -> if (http3.seat.tryTake(into)) return Acquired.Got
                RaceEnd.Tcp -> return Acquired.Elsewhere
                RaceEnd.TooSlow -> return Acquired.Busy
                RaceEnd.Closed, RaceEnd.OneFailed -> {
                    if (!state.isClosed) return Acquired.Elsewhere
                    state.refused.add(call)
                    return Acquired.Closed
                }
                is RaceEnd.Neither -> return Acquired.Refused(end.why)
            }
        }
        return Acquired.Elsewhere
    }

    // The dial goes on for the calls that still wait: only this one gives up.
    private suspend fun withinWait(dial: suspend () -> Came): Came =
        when (val wait = makings.settings.pool.wait) {
            Deadline.UntilClosed -> dial()
            is Deadline.Within -> makings.dials.clock.within(wait.duration, { Came.TooSlow }) { dial() }
        }

    private suspend fun raceWithinWait(race: Http3Race): RaceEnd =
        when (val wait = makings.settings.pool.wait) {
            Deadline.UntilClosed -> race.run()
            is Deadline.Within -> makings.dials.clock.within(wait.duration, { RaceEnd.TooSlow }) { race.run() }
        }

    private fun mayUse11(versions: Versions): Boolean = versions !is Versions.Only

    // ── dialing ─────────────────────────────────────────────────────────────────────────────────────────────────

    private suspend fun dialPicked(offer: List<ApplicationProtocol>): Seated =
        when (val by = learns) {
            Learns.ByAssumption -> dialKnownHttp2()
            is Learns.ByHandshake ->
                when (val came = by.dial(offer)) {
                    is Picked.Failed -> Seated.Failed(came.why)
                    is Picked.Http2 -> overHttp2(came.transport, came.holds)
                    is Picked.Http11 -> {
                        // The server speaks HTTP/1.1: its connection is the pool's first, and the next ones are dialled for HTTP/1.1.
                        if (own.adopt(came.transport, came.holds)) learned.picksHttp11() else came.holds.drop()
                        Seated.Http11
                    }
                }
        }

    private suspend fun dialKnownHttp2(): Seated = overHttp2(makings.dials.known(origin, Http2Alpn), HoldsNothing)

    /** [transport] dials itself, or its link is up already and what it [holds] is closed when no run took it. */
    private suspend fun overHttp2(
        transport: Transport,
        holds: Droppable,
    ): Seated {
        val settings = makings.settings
        val hiding = settings.replay.hidingCompressed(transport.memory)
        val made =
            Http2Shared(
                transport,
                settings.h2,
                origin.scheme,
                makings.replaying,
                makings.watchOf("h2"),
                hiding,
                settings.quietFor(),
                ::http11Only,
            )
        try {
            return seated(made.open(makings.scope, settings.dispatcher, holds).fold({ Outcome.ok(made) }, { Outcome.failed(it.raw()) }))
        } catch (e: CancellationException) {
            made.abort()
            throw e
        }
    }

    /** What a shared connection gives its server before a call that gives up on it makes it suspect: a silent call's limit, and a PING's at most. */
    private fun HttpSettings.quietFor(): Duration =
        when (val limit = silence) {
            Silence.Off -> h2.pingWait
            is Silence.After -> minOf(limit.limit, h2.pingWait)
        }

    private suspend fun dialThrough(connector: ClientConnector): Seated = seated(connector.connect(origin))

    private fun seated(made: Outcome<ClientConnection, Failure>): Seated =
        made.fold(
            { Seated.On(SharedConnection(it, state, makings.settings.pool, makings.dials.clock, makings.ages, makings.scope)) },
            { Seated.Failed(it) },
        )

    // ── ending ───────────────────────────────────────────────────────────────────────────────────────────────────

    override fun over() = sites.forget(this)

    fun stopLending(
        within: Duration,
        by: CloseAsker,
    ) {
        for (seat in seats) seat.stopLending()
        own.stopLending(within, by)
    }

    fun cutAll() {
        for (seat in seats) seat.cut()
        own.cutAll()
    }

    suspend fun awaitPumps() {
        for (seat in seats) seat.awaitEnd()
        own.awaitPumps()
    }

    override fun toString(): String = "Site($origin)"

    private companion object {
        val HTTP3_ALONE = TlsNotPossible(TlsDemand.Http3Check)
        val BOTH = listOf(Http2Alpn, Http1Alpn)

        /** A connection that ended before its first call could go on it is dialled once more, and no more. */
        const val DIALS = 2
    }
}
