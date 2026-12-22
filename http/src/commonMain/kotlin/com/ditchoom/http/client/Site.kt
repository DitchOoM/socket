@file:OptIn(ExperimentalSansIoApi::class, InternalSocketApi::class, InternalHttpApi::class)

package com.ditchoom.http.client

import com.ditchoom.http.ClientConnection
import com.ditchoom.http.ClientConnector
import com.ditchoom.http.HttpVersion
import com.ditchoom.http.HttpWatch
import com.ditchoom.http.InternalHttpApi
import com.ditchoom.http.NotProcessed
import com.ditchoom.http.Origin
import com.ditchoom.http.Unsupported
import com.ditchoom.http.Versions
import com.ditchoom.outcome.EndCode
import com.ditchoom.outcome.Failure
import com.ditchoom.outcome.Outcome
import com.ditchoom.sansio.CloseAsker
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.RecordsRealBytes
import com.ditchoom.sansio.Replaying
import com.ditchoom.sansio.Transport
import com.ditchoom.sansio.Watch
import com.ditchoom.transport.InternalSocketApi
import com.ditchoom.transport.LinkNames
import com.ditchoom.transport.tls.ApplicationProtocol
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlin.concurrent.atomics.AtomicInt
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.decrementAndFetch
import kotlin.time.Duration

/** What a client's connections are made with, the same for every origin. */
@OptIn(RecordsRealBytes::class)
internal class Makings(
    val dials: Dials,
    val settings: HttpSettings,
    val state: PoolState,
    val scope: CoroutineScope,
) {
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
) {
    private sealed interface Learned {
        object Nothing : Learned

        object Http11 : Learned
    }

    /** The `Host` of every request to it, made once. */
    val authority: String = origin.authority.text
    private val state = makings.state
    private val learned = AtomicReference<Learned>(Learned.Nothing)
    private val learns = makings.dials.learns(origin)

    /** The HTTP/1.1 connections. */
    val own = Pool(makings.dials.known(origin, Http1Alpn), makings, { sites.keep(this) }, ::emptied)

    private val picked = SharedSeat(this, makings) { dialPicked(BOTH) }
    private val http2 =
        when (learns) {
            // A server that picks may be asked for HTTP/2 alone, but it is the same one connection.
            is Learns.ByHandshake -> picked
            Learns.ByAssumption -> SharedSeat(this, makings) { dialKnownHttp2() }
        }
    private val http3: Http3Seat = http3Seat()

    private fun http3Seat(): Http3Seat {
        val found = makings.settings.connectors.of(HttpVersion.Http3)
        // HTTP/3 has no cleartext form.
        if (found !is Connectors.Found.One || origin !is Origin.Https) return Http3Seat.None
        val seat = SharedSeat(this, makings) { dialThrough(found.connector) }
        return Http3Seat.Is(seat, Http3Race(origin, seat, ::overTcp, picked::giveUp, sites.http3, makings))
    }

    /** A TCP connection to the origin, dialled when there is none. */
    private suspend fun overTcp(): Came = if (learns === Learns.ByAssumption || knowsHttp11()) Came.Http11 else picked.dialled()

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
        when (into.versions) {
            Versions.Auto -> return tryOverTcp(into, fresh)
            Versions.Http3First -> {
                if (http3 !is Http3Seat.Is) return tryOverTcp(into, fresh)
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
            learns === Learns.ByAssumption || knowsHttp11() -> Acquired.of(own.tryAcquire(into, fresh))
            picked.tryTake(into) -> Acquired.Got
            else -> Acquired.MustWait
        }

    /** As [tryAcquire], waiting for a dial, or for an HTTP/1.1 connection to come free, as long as [PoolLimits.wait] allows. */
    suspend fun acquire(
        into: Exchange,
        fresh: Boolean,
    ): Acquired {
        val versions = into.versions
        if (versions === Versions.Http3First && http3 is Http3Seat.Is && !http3.race.isOff()) {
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

    private fun knowsHttp11(): Boolean {
        if (learned.load() === Learned.Nothing) return false
        if (own.hasConnections()) return true
        learned.store(Learned.Nothing)
        return false
    }

    /** A place on [seat]'s connection, dialled when there is none; [Acquired.Elsewhere] when the server picked HTTP/1.1 and the call may use it. */
    private suspend fun takeShared(
        seat: SharedSeat,
        into: Exchange,
    ): Acquired {
        repeat(DIALS) {
            if (state.isClosed) return Acquired.Closed
            if (seat.tryTake(into)) return Acquired.Got
            val call = into.id.raw
            state.waiting.add(call)
            val came =
                try {
                    seat.dialled()
                } finally {
                    state.waiting.remove(call)
                }
            when (came) {
                Came.Up -> if (seat.tryTake(into)) return Acquired.Got
                Came.Http11 -> return if (mayUse11(into.versions)) Acquired.Elsewhere else Acquired.Refused(Unsupported(HttpVersion.Http2))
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
            state.waiting.add(call)
            val end =
                try {
                    http3.race.run()
                } finally {
                    state.waiting.remove(call)
                }
            when (end) {
                RaceEnd.Http3 -> if (http3.seat.tryTake(into)) return Acquired.Got
                RaceEnd.Tcp -> return Acquired.Elsewhere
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

    private fun mayUse11(versions: Versions): Boolean = versions !is Versions.Only

    // ── dialling ─────────────────────────────────────────────────────────────────────────────────────────────────

    private suspend fun dialPicked(offer: List<ApplicationProtocol>): Seated =
        when (val by = learns) {
            Learns.ByAssumption -> dialKnownHttp2()
            is Learns.ByHandshake ->
                when (val came = by.dial(offer)) {
                    is Picked.Failed -> Seated.Failed(came.why)
                    is Picked.Http2 -> overHttp2(came.transport)
                    is Picked.Http11 -> {
                        // The server speaks HTTP/1.1: its connection is the pool's first, and the next ones are dialled for HTTP/1.1.
                        if (own.adopt(came.transport)) learned.store(Learned.Http11) else came.drop()
                        Seated.Http11
                    }
                }
        }

    private suspend fun dialKnownHttp2(): Seated = overHttp2(makings.dials.known(origin, Http2Alpn))

    private suspend fun overHttp2(transport: Transport): Seated {
        val settings = makings.settings
        val made = Http2Shared(transport, settings.h2, origin.scheme, makings.replaying, makings.watchOf("h2"))
        try {
            return seated(made.open(makings.scope, settings.dispatcher).fold({ Outcome.ok(made) }, { Outcome.failed(it) }))
        } catch (e: CancellationException) {
            made.abort()
            throw e
        }
    }

    private suspend fun dialThrough(connector: ClientConnector): Seated = seated(connector.connect(origin))

    private fun seated(made: Outcome<ClientConnection>): Seated =
        made.fold(
            { Seated.On(SharedConnection(it, state, makings.settings.pool, makings.dials.clock, makings.scope)) },
            { Seated.Failed(it) },
        )

    // ── ending ───────────────────────────────────────────────────────────────────────────────────────────────────

    /** Listed with the client from its first dial, so that the client's end finds what it opens. */
    fun keep() = sites.keep(this)

    /** A connection of this origin ended: with none left the client forgets the origin. */
    fun emptied() {
        // A client that is ending still has to say what its end cut here.
        if (state.isClosed || !isEmpty()) return
        sites.forget(this)
        // One dialled meanwhile: listed again, whichever of the two looked last.
        if (!isEmpty()) sites.keep(this)
    }

    private fun isEmpty(): Boolean = !own.hasConnections() && seats.all { it.isEmpty }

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
        val BOTH = listOf(Http2Alpn, Http1Alpn)

        /** A connection that ended before its first call could go on it is dialled once more, and no more. */
        const val DIALS = 2
    }
}

/** What a dial for a [SharedSeat] made. */
internal sealed interface Seated {
    class On(
        val connection: SharedConnection,
    ) : Seated

    /** The server picked HTTP/1.1. */
    object Http11 : Seated

    class Failed(
        val why: Failure,
    ) : Seated
}

/** What a caller who waited for a dial is told. */
internal sealed interface Came {
    object Up : Came

    object Http11 : Came

    /** Still dialling when a race stopped waiting for it alone. */
    object NotYet : Came

    object Closed : Came

    class Failed(
        val why: Failure,
    ) : Came
}

/**
 * The place of an origin's one shared connection: vacant, being dialled (every caller waits for the one dial, which goes on when a caller
 * leaves), or taken. Connections that left the place finish the calls they carry; the client's end waits for them too.
 */
internal class SharedSeat(
    private val site: Site,
    private val makings: Makings,
    private val dial: suspend () -> Seated,
) {
    private sealed interface Now {
        object Vacant : Now

        class Dialling : Now {
            val came = CompletableDeferred<Came>()

            val job = CompletableDeferred<Job>()

            /** How many wait for it, or [GIVEN_UP] and below: one word, so that nobody joins a dial that is being given up. */
            private val waiting = AtomicInt(0)

            /** Waits for it with the others; false when it was given up. */
            fun join(): Boolean {
                while (true) {
                    val n = waiting.load()
                    if (n < 0) return false
                    if (waiting.compareAndSet(n, n + 1)) return true
                }
            }

            fun left() = waiting.decrementAndFetch().let { }

            /** Ends it when at most one waits for it, the race that gives it up; one that others wait for too is theirs. */
            fun giveUp() {
                while (true) {
                    val n = waiting.load()
                    if (n !in 0..1) return
                    if (waiting.compareAndSet(n, GIVEN_UP)) break
                }
                if (job.isCompleted) job.getCompleted().cancel()
            }

            private companion object {
                const val GIVEN_UP = -2
            }
        }

        class On(
            val connection: SharedConnection,
        ) : Now
    }

    private val now = AtomicReference<Now>(Now.Vacant)

    /** Every connection made here and not over yet: the one in the place, and those that left it. */
    private val alive = AtomicReference<List<SharedConnection>>(emptyList())

    val isEmpty: Boolean get() = now.load() === Now.Vacant && alive.load().isEmpty()

    /** A place on the connection there is. */
    fun tryTake(into: Exchange): Boolean {
        val on = now.load()
        if (on !is Now.On) return false
        if (!on.connection.take()) {
            now.compareAndSet(on, Now.Vacant).let { }
            return false
        }
        into.lease.given(on.connection, 0, on.connection.idleNanos())
        return true
    }

    /** Waits for the connection: the dial under way, or one begun here; one that was given up is waited out, and dialled again. */
    suspend fun dialled(): Came {
        while (true) {
            when (val at = now.load()) {
                is Now.On -> return Came.Up
                is Now.Dialling -> if (at.join()) return awaited(at) else at.job.await().join()
                Now.Vacant -> {
                    val next = Now.Dialling()
                    if (now.compareAndSet(at, next)) {
                        begin(next)
                        if (next.join()) return awaited(next)
                    }
                }
            }
        }
    }

    private suspend fun awaited(dialling: Now.Dialling): Came {
        try {
            return dialling.came.await()
        } finally {
            dialling.left()
        }
    }

    /** A race was won elsewhere: a dial only the race waited for ends, and a connection that never carried a call is closed. */
    fun giveUp() {
        when (val at = now.load()) {
            Now.Vacant -> Unit
            is Now.Dialling -> at.giveUp()
            is Now.On -> at.connection.retireUnused()
        }
    }

    private fun begin(dialling: Now.Dialling) {
        site.keep()
        dialling.job.complete(
            makings.scope.launch {
                var seated: Seated = Seated.Failed(NotProcessed(EndCode.None))
                try {
                    seated = dial()
                } finally {
                    took(dialling, seated)
                }
            },
        )
        // The client closed between its caller's check and here: it may not have seen this dial.
        if (makings.state.isClosed) close(dialling)
    }

    private fun took(
        dialling: Now.Dialling,
        seated: Seated,
    ) {
        when (seated) {
            is Seated.On -> {
                val connection = seated.connection
                add(connection)
                makings.scope.launch {
                    connection.connection.awaitEnd().let { }
                    over(connection)
                }
                now.compareAndSet(dialling, Now.On(connection)).let { }
                connection.startReaper()
                if (makings.state.isClosed) connection.retire()
                dialling.came.complete(if (makings.state.isClosed) Came.Closed else Came.Up)
            }
            Seated.Http11 -> {
                now.compareAndSet(dialling, Now.Vacant).let { }
                dialling.came.complete(Came.Http11)
            }
            is Seated.Failed -> {
                now.compareAndSet(dialling, Now.Vacant).let { }
                dialling.came.complete(if (makings.state.isClosed) Came.Closed else Came.Failed(seated.why))
                site.emptied()
            }
        }
    }

    private fun add(connection: SharedConnection) {
        while (true) {
            val before = alive.load()
            if (alive.compareAndSet(before, before + connection)) return
        }
    }

    private fun over(connection: SharedConnection) {
        val at = now.load()
        if (at is Now.On && at.connection === connection) now.compareAndSet(at, Now.Vacant).let { }
        while (true) {
            val before = alive.load()
            if (alive.compareAndSet(before, before - connection)) break
        }
        site.emptied()
    }

    // A dial under way when the client ends has no call to carry: its callers are told, and it ends with its coroutine.
    private fun close(dialling: Now.Dialling) {
        dialling.came.complete(Came.Closed)
        if (dialling.job.isCompleted) dialling.job.getCompleted().cancel()
    }

    fun stopLending() {
        val at = now.load()
        if (at is Now.Dialling) close(at)
        for (connection in alive.load()) connection.retire()
    }

    fun cut() {
        val at = now.load()
        if (at is Now.Dialling) close(at)
        for (connection in alive.load()) connection.connection.abort()
    }

    suspend fun awaitEnd() {
        val at = now.load()
        if (at is Now.Dialling && at.job.isCompleted) at.job.getCompleted().join()
        for (connection in alive.load()) connection.connection.awaitEnd().let { }
    }
}

/** The origins of a client: found by origin, made on first use, forgotten once their last connection ended. */
internal class Sites(
    private val makings: Makings,
) {
    private val byOrigin = AtomicReference<Map<Origin, Site>>(emptyMap())

    /** What was learned of HTTP/3 to each origin: it outlives the origin's site. */
    val http3 = Http3Memory()

    /** Every site that has, or is making, a connection: what the client's end ends. A site found twice at once may be here twice. */
    private val alive = AtomicReference<List<Site>>(emptyList())

    fun at(origin: Origin): Site {
        var made: Made = Made.Not
        while (true) {
            val before = byOrigin.load()
            val found = before[origin]
            if (found != null) return found
            val site =
                when (val m = made) {
                    is Made.Is -> m.site
                    Made.Not -> Site(origin, makings, this).also { made = Made.Is(it) }
                }
            if (byOrigin.compareAndSet(before, before + (origin to site))) return site
        }
    }

    private sealed interface Made {
        object Not : Made

        class Is(
            val site: Site,
        ) : Made
    }

    /** [site] is about to open a connection. */
    fun keep(site: Site) {
        while (true) {
            val before = alive.load()
            if (site in before || alive.compareAndSet(before, before + site)) break
        }
        while (true) {
            val before = byOrigin.load()
            if (site.origin in before || byOrigin.compareAndSet(before, before + (site.origin to site))) return
        }
    }

    fun forget(site: Site) {
        while (true) {
            val before = byOrigin.load()
            if (before[site.origin] !== site || byOrigin.compareAndSet(before, before - site.origin)) break
        }
        while (true) {
            val before = alive.load()
            if (alive.compareAndSet(before, before - site)) return
        }
    }

    fun all(): List<Site> = alive.load()

    /** How many origins the client remembers (tests). */
    fun count(): Int = byOrigin.load().size
}

/** The connectors a client was given, by the version each makes. */
internal class Connectors(
    private val all: List<ClientConnector>,
) {
    sealed interface Found {
        object None : Found

        class One(
            val connector: ClientConnector,
        ) : Found
    }

    fun with(connector: ClientConnector): Connectors = Connectors(all.filter { it.version != connector.version } + connector)

    fun of(version: HttpVersion): Found {
        for (c in all) if (c.version == version) return Found.One(c)
        return Found.None
    }

    companion object {
        val None = Connectors(emptyList())
    }
}
