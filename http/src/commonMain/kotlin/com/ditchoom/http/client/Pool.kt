@file:OptIn(
    com.ditchoom.io.InternalIoApi::class,
    com.ditchoom.sansio.ExperimentalSansIoApi::class,
    com.ditchoom.transport.InternalSocketApi::class,
    com.ditchoom.sansio.InternalSansIoApi::class,
)

package com.ditchoom.http.client

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.http.HttpWatch
import com.ditchoom.http.RequestUnfinished
import com.ditchoom.http.h1.H1Calls
import com.ditchoom.http.h1.H1Lent
import com.ditchoom.http.h1.H1Retired
import com.ditchoom.http.h1.H1RetiredWhy
import com.ditchoom.http.h1.H1Reuse
import com.ditchoom.http.h1.Http1
import com.ditchoom.http.h1.Http1Session
import com.ditchoom.http.tell
import com.ditchoom.io.Begins
import com.ditchoom.io.Deadline
import com.ditchoom.io.Droppable
import com.ditchoom.io.HoldsNothing
import com.ditchoom.io.startOwed
import com.ditchoom.outcome.End
import com.ditchoom.outcome.EndCode
import com.ditchoom.outcome.Failure
import com.ditchoom.sansio.Clock
import com.ditchoom.sansio.CloseAsker
import com.ditchoom.sansio.Level
import com.ditchoom.sansio.Nanos
import com.ditchoom.sansio.Replaying
import com.ditchoom.sansio.Seq
import com.ditchoom.sansio.Session
import com.ditchoom.sansio.Transport
import com.ditchoom.sansio.after
import com.ditchoom.transport.InternalSocketApi
import kotlinx.coroutines.launch
import kotlin.concurrent.Volatile
import kotlin.concurrent.atomics.AtomicInt
import kotlin.concurrent.atomics.AtomicLong
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.incrementAndFetch
import kotlin.coroutines.Continuation
import kotlin.coroutines.resume
import kotlin.time.Duration
import kotlin.time.Duration.Companion.nanoseconds
import kotlin.time.Duration.Companion.seconds

/** Where an attempt sits on its connection: what its caller says to the connection's lane goes through it. Any thread. */
internal interface Placement {
    /** The caller waits from now: the lane may run the attempt. */
    fun submit(seq: Seq)

    /** The caller left the attempt. */
    fun left(
        seq: Seq,
        lease: Long,
    )

    /** Ends the attempt with its caller still waiting: the caller is resumed with the end it comes to. */
    fun cut(lease: Long)

    /** After [cut]: the connection may still have a piece of [lent], the attempt's content, and its owner wants it back. */
    fun letGo(lent: ReadBuffer)

    /** The request content has something new to offer. */
    fun contentReady()

    /** The server's time at [now], as [com.ditchoom.http.ClientConnection.peersTime]. */
    fun serversTime(now: Long): Long = now

    /** Whether the server has room, as [com.ditchoom.http.ClientConnection.givesRoom]. */
    fun givesRoom(): Boolean = true

    /** Whether the attempt still needs a stream of a connection it shares: one of its own is its stream. */
    fun needsStream(): Boolean = false

    /** Whether another call has a stream of the connection: it ends one day, and this attempt goes on. */
    fun othersRun(): Boolean = false

    /** The server's time at which the last stream of another call ended. */
    fun othersRanUntil(): Long = 0L

    /** Ends an attempt that has no stream yet, as one that was never sent. */
    fun noStreamCame() = Unit
}

/** The attempt has no connection yet. */
internal object NotPlaced : Placement {
    override fun submit(seq: Seq) = Unit

    override fun left(
        seq: Seq,
        lease: Long,
    ) = Unit

    override fun cut(lease: Long) = Unit

    override fun letGo(lent: ReadBuffer) = Unit

    override fun contentReady() = Unit
}

/** A pool slot: nothing, or a connection (a retired one is free to take). */
internal sealed interface Slot {
    object Vacant : Slot
}

/** A connection lent to one attempt: its own (HTTP/1.1), or one it shares. */
internal sealed interface Carrier : Slot {
    /** Puts [reception]'s [turn] on the connection under [lease]: false when the connection has ended. */
    fun place(
        reception: Reception,
        turn: Turn,
        lease: Long,
    ): Boolean

    /** The attempt could not be placed: the connection is given back, or retired. */
    fun unplaced(lease: Long)
}

/**
 * One HTTP/1.1 connection: a session with one in-flight place and no reconnect, its machine, and its lease word.
 *
 * The lease word is the whole of its pool state, so no state is a combination of flags: an even value ≥ 0 is idle, an
 * odd value is lent (the value is the borrower's lease, so only that borrower can give it back), [RETIRED] is over. Every
 * transition is one compare-and-set; whoever moves it out of a lent value releases the permit the lease held.
 */
internal class Conn(
    private val pool: Pool,
    settings: HttpSettings,
    memory: BufferFactory,
    replaying: Replaying,
    /** When it was dialled, on the client's [AgeClock], as [idleSince] and [retireAt]. */
    val born: Long,
    /** Whether it tells facts ([Http1]), and as which link. */
    val watch: HttpWatch = HttpWatch.Off,
) : Carrier {
    val hiding = settings.replay.hidingPlain(memory)
    private val protocol = Http1Session(settings.h1, memory, watch, hiding)
    val machine: H1Calls = protocol.client

    /** Whether the server's answer is read: not while its block leaves it unread and the connection holds no more. */
    val room = ServersRoom()

    /** Made with its recorder, when it has one, so a call made before the link is up is kept too. */
    val session: Session = Session(RoomWatched(protocol, room), replaying)
    val lease = AtomicLong(FIRST_LEASE)

    /** Whether it is lent again once it is idle. */
    @Volatile
    private var lending: Lending = Lending.GoesOn

    val isOutlived: Boolean get() = lending is Lending.Over

    /** Its network lies beside a VPN: what it carries is its last. Any thread. */
    fun outlived() {
        lending = Lending.Over
        pool.retireOutlived(this)
    }

    val line = Line(this, pool).also { session.watchMoves(it) }

    /** When it last went idle, and when it must be retired if still idle: written before the lease is given back. */
    var idleSince = 0L
    var retireAt = 0L

    /** The coroutine that runs this connection's session: over once the link ended and the pool let it go. It begins when it is dialled. */
    val pump = Pump()

    override fun place(
        reception: Reception,
        turn: Turn,
        lease: Long,
    ): Boolean = line.place(reception, turn, lease)

    override fun unplaced(lease: Long) = pool.retire(this, lease).let { }

    /** Ends the link now: an idle connection retired, or one whose exchange the caller left. */
    fun abort() = session.close(Duration.ZERO, EndCode.None)

    /**
     * Ends the link in order: the machine says its goodbye (the FIN) on the lane, and [within] later, if the peer has not answered it,
     * the link is aborted. A session already over has nothing to say.
     */
    fun close(
        within: Duration,
        by: CloseAsker,
    ) {
        val goodbye = protocol.goodbye(session, by)
        session.reserve(goodbye, full = { }, ended = { }) { seq -> goodbye.submitted(seq) }
        session.close(within, EndCode.None)
    }

    override fun toString(): String = "Conn(lease=${lease.load()})"

    companion object {
        const val RETIRED = -1L
        const val FIRST_LEASE = 1L

        fun isIdle(word: Long): Boolean = word >= 0 && word and 1L == 0L

        fun isLent(word: Long): Boolean = word > 0 && word and 1L == 1L
    }
}

/** Whether a connection is lent again. */
private sealed interface Lending {
    object GoesOn : Lending

    object Over : Lending
}

/** A small set of call numbers, lock-free: one array moved by compare-and-set. Only calls that wait for a permit touch it. */
internal class CallSet {
    private val calls = AtomicReference(LongArray(0))

    fun add(call: Long) {
        while (true) {
            val now = calls.load()
            if (calls.compareAndSet(now, now + call)) return
        }
    }

    fun remove(call: Long) {
        while (true) {
            val now = calls.load()
            val at = now.indexOf(call)
            if (at < 0) return
            val next = LongArray(now.size - 1) { if (it < at) now[it] else now[it + 1] }
            if (calls.compareAndSet(now, next)) return
        }
    }

    fun snapshot(): LongArray = calls.load()
}

/**
 * The connections of one origin. Lock-free: [PoolLimits.maxConnections] [Permits] (one per lent connection), an array
 * of slots, and each connection's lease word. Acquire takes a permit (waiting first come, first served under
 * [PoolLimits.wait]), then the most recently idle connection, else dials one into a free slot.
 */
internal class Pool(
    /** What each connection dials itself on. */
    private val transport: Transport,
    private val makings: Makings,
    /** A connection is about to be dialled, and one has ended: what holds the origin's [Site]. */
    private val dialing: () -> Unit = {},
    private val emptied: () -> Unit = {},
) {
    private val settings = makings.settings
    private val scope = makings.scope
    internal val state = makings.state
    private val limits = settings.pool
    val clock: Clock = transport.clock
    private val ages = makings.ages

    private fun retired(
        conn: Conn,
        why: H1RetiredWhy,
    ) = conn.watch.tell(Http1, Level.Info) { link -> H1Retired(link, why) }

    private val permits = Permits(limits.maxConnections)

    private val slots = Array(limits.maxConnections) { AtomicReference<Slot>(Slot.Vacant) }

    /** How long a connection that says its goodbye gets to be answered before it is aborted; set when lending stops. */
    private val goodbyeWithin = AtomicLong(0)

    /** Who asked for the goodbye the connections say as they go idle after lending stopped. */
    private val goodbyeBy = AtomicReference<CloseAsker>(CloseAsker.App)
    private val reaping = AtomicInt(0)
    private val idleNanos = limits.idleFor.inWholeNanoseconds
    private val lifetimeNanos =
        when (val l = limits.lifetime) {
            Lifetime.Unbounded -> Long.MAX_VALUE
            is Lifetime.Bounded -> l.lifetime.inWholeNanoseconds
        }

    /** How many connections were dialled. */
    val dialled = AtomicLong(0)

    /** See [PoolState.refusedLate]. */
    val refusedLate: Long get() = state.refusedLate

    fun refuseLate() = state.refuseLate()

    fun pause(point: Int) = state.pause(point)

    val isClosed: Boolean get() = state.isClosed

    /** Whether any connection is up, or being dialled. */
    fun hasConnections(): Boolean {
        for (slot in slots) {
            val c = slot.load()
            if (c is Conn && c.lease.load() != Conn.RETIRED) return true
        }
        return false
    }

    /**
     * Takes a connection that is already up on [link], whose first run is on it, as the pool's: idle, ready to be lent. False when there is
     * no slot free for it, or the pool closed: the connection is the caller's to close. True: it is this pool's, which drops what it
     * [holds] when its session ended before a run took the link.
     */
    fun adopt(
        link: Transport,
        holds: Droppable,
    ): Boolean {
        if (isClosed) return false
        val now = ages.now().raw
        val conn = Conn(this, settings, transport.memory, makings.replaying, now, makings.watchOf("h1"))
        conn.idleSince = now
        conn.retireAt = Nanos(now).after(maxOf(limits.idleFor, FIRST_CALL)).raw
        conn.lease.store(Conn.FIRST_LEASE + 1)
        for (slot in slots) {
            val current = slot.load()
            if (current is Conn && current.lease.load() != Conn.RETIRED) continue
            if (!slot.compareAndSet(current, conn)) continue
            dialled.incrementAndFetch().let { }
            pumped(conn, link, holds)
            startReaper()
            if (isClosed) stopLending()
            return true
        }
        return false
    }

    /**
     * Runs [conn]'s session on [link]. The run always begins, also in a pump cancelled before its first turn: it is what ends the call that
     * waits on the connection. A link that is up already [holds] the socket, which is closed when no run took it.
     */
    private fun pumped(
        conn: Conn,
        link: Transport,
        holds: Droppable = HoldsNothing,
    ) {
        dialing()
        conn.pump.began(
            scope.startOwed(holds, pumpOf(settings.dispatcher), Begins.Always, work = { conn.session.runOn(link).let { } }) {
                linkEnded(conn)
                emptied()
            },
        )
    }

    /**
     * Lends [into] a connection without waiting: [GOT] with [Exchange.conn], [Exchange.lease] and [Exchange.idleFor] set;
     * [WAIT] when every permit is lent ([acquire] then waits); [CLOSED] once the pool closed. Not a suspend function, so
     * a call that finds a permit allocates no frame for it. [fresh] skips idle connections (a retry after a reused one
     * failed).
     */
    fun tryAcquire(
        into: Exchange,
        fresh: Boolean,
    ): Int {
        while (true) {
            if (isClosed) return CLOSED
            if (!permits.tryAcquire()) return WAIT
            when (val got = withPermit(into, fresh)) {
                LOST_PERMIT -> continue
                else -> return got
            }
        }
    }

    /** As [tryAcquire], waiting for a permit first come, first served: [BUSY] past [PoolLimits.wait]. */
    suspend fun acquire(
        into: Exchange,
        fresh: Boolean,
    ): Int {
        while (true) {
            if (isClosed) return CLOSED
            if (!permits.tryAcquire()) {
                val call = into.id.raw
                into.tracking.waits(CallWord.FOR_CONNECTION)
                state.waiting.add(call)
                try {
                    when (val w = limits.wait) {
                        Deadline.UntilClosed -> permits.acquire()
                        is Deadline.Within -> if (!permits.acquireWithin(w, clock)) return BUSY
                    }
                    // Woken by a permit: if the pool closed meanwhile this call was never sent, and the report must name it.
                    if (isClosed) {
                        state.refused.add(call)
                        permits.release()
                        return CLOSED
                    }
                } finally {
                    state.waiting.remove(call)
                }
            }
            when (val got = withPermit(into, fresh)) {
                LOST_PERMIT -> continue
                else -> return got
            }
        }
    }

    private fun withPermit(
        into: Exchange,
        fresh: Boolean,
    ): Int {
        if (isClosed) {
            permits.release()
            return CLOSED
        }
        pause(AFTER_PERMIT)
        // Holding a permit, a connection is idle or a slot is free: lent connections hold the other permits.
        return lend(into, fresh)
    }

    /** With a permit held: an idle connection, else a dial into a free slot. [LOST_PERMIT] when it must be taken again. */
    private fun lend(
        into: Exchange,
        fresh: Boolean,
    ): Int {
        // The connection this lend dialled, made once however often it looks again for a slot.
        var dial: Slot = Slot.Vacant
        while (true) {
            val now = ages.now().raw
            if (!fresh) {
                val idle = mostRecentIdle()
                if (idle is Conn) {
                    val word = idle.lease.load()
                    if (Conn.isIdle(word) && idle.lease.compareAndSet(word, word + 1)) {
                        pause(AFTER_LEASE)
                        if (now >= idle.retireAt || now - idle.born >= lifetimeNanos) {
                            // Lent to us and too old to lend: retire it under our lease and keep the permit.
                            if (idle.lease.compareAndSet(word + 1, Conn.RETIRED)) {
                                retired(idle, H1RetiredWhy.TooOldToLend)
                                idle.abort()
                                continue
                            }
                            // The link ended under us and its end released our permit.
                            return LOST_PERMIT
                        }
                        into.lease.given(idle, word + 1, now - idle.idleSince)
                        idle.watch.tell(Http1, Level.Info) { link -> H1Lent(link, H1Reuse.Reused((now - idle.idleSince).nanoseconds)) }
                        return GOT
                    }
                    continue
                }
            }
            for (i in slots.indices) {
                val slot = slots[i]
                val current = slot.load()
                if (current is Conn && current.lease.load() != Conn.RETIRED) continue
                val conn =
                    when (val d = dial) {
                        is Conn -> d
                        else -> Conn(this, settings, transport.memory, makings.replaying, now, makings.watchOf("h1")).also { dial = it }
                    }
                if (slot.compareAndSet(current, conn)) {
                    dialled.incrementAndFetch().let { }
                    into.tracking.waits(CallWord.CONNECTING)
                    // Closed since the permit: whoever closed the pool may have looked at this slot before. The connection ends as it
                    // begins, and its end gives the permit back.
                    val late = isClosed
                    if (late) conn.abort()
                    pumped(conn, transport)
                    if (late) return CLOSED
                    into.lease.given(conn, Conn.FIRST_LEASE, FRESH)
                    conn.watch.tell(Http1, Level.Info) { link -> H1Lent(link, H1Reuse.Dialled) }
                    return GOT
                }
            }
            if (fresh) retireOldestIdle()
            // Otherwise a slot is between owners (a give-back in flight): look again.
        }
    }

    /** The idle connection that went idle last, or [Slot.Vacant] when none is idle. */
    private fun mostRecentIdle(): Slot {
        var best: Slot = Slot.Vacant
        for (slot in slots) {
            val c = slot.load()
            if (c !is Conn || !Conn.isIdle(c.lease.load())) continue
            val b = best
            if (b !is Conn || c.idleSince > b.idleSince) best = c
        }
        return best
    }

    private fun retireOldestIdle() {
        var oldest: Slot = Slot.Vacant
        for (slot in slots) {
            val c = slot.load()
            if (c !is Conn || !Conn.isIdle(c.lease.load())) continue
            val o = oldest
            if (o !is Conn || c.idleSince < o.idleSince) oldest = c
        }
        val c = oldest
        if (c !is Conn) return
        val word = c.lease.load()
        if (Conn.isIdle(word) && c.lease.compareAndSet(word, Conn.RETIRED)) {
            retired(c, H1RetiredWhy.NoRoomToKeep)
            c.abort()
        }
    }

    /**
     * On the lane, an exchange on [conn] under [lease] ended: idle again when [reusable], else retired. [keepAlive] is
     * the server's `Keep-Alive: timeout` in nanoseconds, or [NO_KEEP_ALIVE]. Resumes [caller] last, so a call it makes
     * next finds the connection idle instead of dialing another.
     */
    fun giveBack(
        conn: Conn,
        lease: Long,
        reusable: Boolean,
        keepAlive: Long,
        caller: Continuation<Unit>,
    ) {
        putBack(conn, lease, reusable, keepAlive)
        caller.resume(Unit)
    }

    private fun putBack(
        conn: Conn,
        lease: Long,
        reusable: Boolean,
        keepAlive: Long,
    ) {
        val now = ages.now().raw
        var keepFor = idleNanos
        if (keepAlive != NO_KEEP_ALIVE) keepFor = minOf(keepFor, keepAlive - KEEP_ALIVE_MARGIN)
        if (reusable && conn.isOutlived && conn.lease.compareAndSet(lease, Conn.RETIRED)) {
            retired(conn, H1RetiredWhy.BesideVpn)
            permits.release()
            conn.abort()
            return
        }
        if (reusable && !isClosed && keepFor > 0 && now - conn.born < lifetimeNanos) {
            conn.idleSince = now
            conn.retireAt = Nanos(now).after(keepFor.nanoseconds).raw
            pause(BEFORE_IDLE)
            if (conn.lease.compareAndSet(lease, lease + 1)) {
                permits.release()
                startReaper()
                // The pool stopped lending since it was asked above, and looked at this connection while it was still lent.
                if (isClosed) closeIdle(goodbyeWithin.load().nanoseconds, goodbyeBy.load())
                // And the same of a VPN that came up since.
                if (conn.isOutlived) retireOutlived(conn)
            }
            return
        }
        if (reusable && isClosed && conn.lease.compareAndSet(lease, Conn.RETIRED)) {
            // The pool is ending gracefully and this exchange was answered whole: the connection says its goodbye, as an idle one does.
            retired(conn, H1RetiredWhy.NoRoomToKeep)
            permits.release()
            conn.close(goodbyeWithin.load().nanoseconds, goodbyeBy.load())
            return
        }
        retire(conn, lease, if (reusable) H1RetiredWhy.NoRoomToKeep else H1RetiredWhy.NotReusable)
    }

    /** [conn], which is not to be lent again, ends now when it is idle; a lent one when its exchange ends ([putBack]). */
    fun retireOutlived(conn: Conn) {
        while (true) {
            val word = conn.lease.load()
            if (!Conn.isIdle(word)) return
            if (!conn.lease.compareAndSet(word, Conn.RETIRED)) continue
            retired(conn, H1RetiredWhy.BesideVpn)
            conn.abort()
            return
        }
    }

    /** The borrower under [lease] ends [conn]: the link is aborted. False when the connection was no longer its own. */
    fun retire(
        conn: Conn,
        lease: Long,
        why: H1RetiredWhy = H1RetiredWhy.BorrowerLeft,
    ): Boolean {
        if (!conn.lease.compareAndSet(lease, Conn.RETIRED)) return false
        retired(conn, why)
        permits.release()
        conn.abort()
        return true
    }

    /** The connection's session ended for good (its link closed, or the pool's scope was cancelled). */
    private fun linkEnded(conn: Conn) {
        while (true) {
            val word = conn.lease.load()
            if (word == Conn.RETIRED) return
            if (conn.lease.compareAndSet(word, Conn.RETIRED)) {
                retired(conn, H1RetiredWhy.LinkEnded)
                if (Conn.isLent(word)) permits.release()
                return
            }
        }
    }

    /**
     * Closes idle connections once they reach their retire time, on the client's [AgeClock]. It ends when none is idle, so a client with none
     * keeps no timer; the next connection that is given back starts it again.
     */
    private fun startReaper() {
        if (!reaping.compareAndSet(0, 1)) return
        scope.launch {
            val floor = maxOf(idleNanos, MIN_REAP_NANOS)
            while (!isClosed) {
                val now = ages.now().raw
                var next = Nanos(now).after(floor.nanoseconds).raw
                var anyIdle = false
                for (slot in slots) {
                    val c = slot.load()
                    if (c !is Conn) continue
                    val word = c.lease.load()
                    if (!Conn.isIdle(word)) continue
                    if (now >= c.retireAt) {
                        if (c.lease.compareAndSet(word, Conn.RETIRED)) {
                            retired(c, H1RetiredWhy.IdleTooLong)
                            c.abort()
                        }
                    } else {
                        anyIdle = true
                        if (c.retireAt < next) next = c.retireAt
                    }
                }
                if (!anyIdle) return@launch rest()
                ages.sleepUntil(Nanos(next))
            }
        }
    }

    /** The reaper ends, unless a connection became idle since it looked: whoever gave that one back found a reaper running. */
    private fun rest() {
        pause(BEFORE_REAPER_RESTS)
        reaping.store(0)
        if (slots.any { isIdle(it.load()) }) startReaper()
    }

    private fun isIdle(at: Any): Boolean = at is Conn && Conn.isIdle(at.lease.load())

    fun refusal(): Failure = state.refusal()

    /**
     * No more lending: idle connections close in order now, a lent one when its exchange ends (it is not lent again); each is aborted
     * if the peer has not answered its goodbye within [within].
     */
    fun stopLending(
        within: Duration = Duration.ZERO,
        by: CloseAsker = CloseAsker.App,
    ) {
        goodbyeBy.store(by)
        goodbyeWithin.store(within.inWholeNanoseconds.coerceAtLeast(0))
        state.close()
        closeIdle(within, by)
    }

    private fun closeIdle(
        within: Duration,
        by: CloseAsker,
    ) {
        for (slot in slots) {
            val c = slot.load()
            if (c !is Conn) continue
            val word = c.lease.load()
            if (Conn.isIdle(word) && c.lease.compareAndSet(word, Conn.RETIRED)) {
                retired(c, H1RetiredWhy.NoRoomToKeep)
                c.close(within, by)
            }
        }
    }

    /** Ends every connection's link now, a lent one's exchange with it. */
    fun cutAll() {
        state.close()
        for (slot in slots) {
            val c = slot.load()
            if (c is Conn) {
                c.abort()
                // A dial under way ends with its coroutine; a link already up ended with the abort.
                c.pump.cancel()
            }
        }
    }

    /** Waits until every connection's pump is over: its link ended and its exchange, if any, was answered or cut. */
    suspend fun awaitPumps() {
        for (slot in slots) {
            val c = slot.load()
            if (c is Conn) c.pump.join()
        }
    }

    /** What the end cut on these connections before any response head came, after [awaitPumps]: the requests, and the first end that cut one. */
    fun owing(): Owing {
        val found = ArrayList<RequestUnfinished>()
        var firstEnd: End = End.WeClosed(EndCode.None)
        for (slot in slots) {
            val c = slot.load()
            if (c !is Conn || !c.line.owes()) continue
            if (found.isEmpty()) firstEnd = c.line.endOfOwed()
            found.add(c.line.owedRequest())
        }
        return Owing(found, firstEnd)
    }

    /** How many permits no call holds (tests). */
    fun freePermits(): Int = permits.available()

    /** How many connections are idle now (tests). */
    fun idleCount(): Int =
        slots.count {
            val c = it.load()
            c is Conn && Conn.isIdle(c.lease.load())
        }

    /** How many connections are lent now (tests). */
    fun lentCount(): Int =
        slots.count {
            val c = it.load()
            c is Conn && Conn.isLent(c.lease.load())
        }

    companion object {
        const val GOT = 0
        const val BUSY = 1
        const val CLOSED = 2
        const val WAIT = 3
        private const val LOST_PERMIT = 4

        const val NO_KEEP_ALIVE = -1L
        const val FRESH = -1L

        /** A connection dialled for a call is kept this long for it to come, whatever the idle limit says. */
        val FIRST_CALL = 1.seconds

        /** A connection the server keeps for N seconds is retired this much before. */
        const val KEEP_ALIVE_MARGIN = 1_000_000_000L
        private const val MIN_REAP_NANOS = 1_000_000_000L

        // Pause points (tests).
        const val AFTER_PERMIT = 1
        const val AFTER_LEASE = 2
        const val BEFORE_IDLE = 3
        const val BEFORE_SETTLE = 4
        const val BEFORE_HOLD = 5
        const val BEFORE_SUBMIT = 6

        /** The silence watch found a call past its limit and is about to end it. */
        const val BEFORE_SILENCE_CUT = 90
        const val AT_SILENCE_READING = 91

        /** It looked for the last time whether a byte came, and is about to take the call's end. */
        const val AT_SILENCE_VERDICT = 92

        /** A reaper found nothing idle, and has not said yet that it ends. */
        const val BEFORE_REAPER_RESTS = 7

        val NoPause: (Int) -> Unit = {}
    }
}
