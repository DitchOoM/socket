@file:OptIn(com.ditchoom.transport.InternalSocketApi::class)

package com.ditchoom.http.client

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.http.HttpWatch
import com.ditchoom.http.h1.H1Client
import com.ditchoom.http.h1.H1Lent
import com.ditchoom.http.h1.H1Retired
import com.ditchoom.http.h1.H1RetiredWhy
import com.ditchoom.http.h1.H1Reuse
import com.ditchoom.http.h1.Http1
import com.ditchoom.http.h1.Http1Session
import com.ditchoom.http.tell
import com.ditchoom.io.Deadline
import com.ditchoom.outcome.EndCode
import com.ditchoom.sansio.Clock
import com.ditchoom.sansio.Level
import com.ditchoom.sansio.Nanos
import com.ditchoom.sansio.RecordsRealBytes
import com.ditchoom.sansio.Replaying
import com.ditchoom.sansio.Session
import com.ditchoom.sansio.Transport
import com.ditchoom.sansio.Watch
import com.ditchoom.sansio.after
import com.ditchoom.transport.InternalSocketApi
import com.ditchoom.transport.LinkNames
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.concurrent.atomics.AtomicInt
import kotlin.concurrent.atomics.AtomicLong
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.incrementAndFetch
import kotlin.coroutines.Continuation
import kotlin.coroutines.resume
import kotlin.time.Duration
import kotlin.time.Duration.Companion.nanoseconds

/** A pool slot: nothing, or a connection (a retired one is free to take). */
internal sealed interface Slot {
    object Vacant : Slot
}

/**
 * One HTTP/1.1 connection: a session with one in-flight place and no reconnect, its machine, and its lease word.
 *
 * The lease word is the whole of its pool state, so no state is a combination of flags: an even value ≥ 0 is idle, an
 * odd value is lent (the value is the borrower's lease, so only that borrower can give it back), [RETIRED] is over. Every
 * transition is one compare-and-set; whoever moves it out of a lent value releases the permit the lease held.
 */
internal class Conn(
    pool: Pool,
    settings: HttpSettings,
    memory: BufferFactory,
    replaying: Replaying,
    /** When it was dialled, on the transport's clock. */
    val born: Long,
    /** Whether it tells facts ([Http1]), and as which link. */
    val watch: HttpWatch = HttpWatch.Off,
) : Slot {
    private val protocol = Http1Session(settings.h1, memory, watch)
    val machine: H1Client = protocol.client

    /** Made with its recorder, when it has one, so a call made before the link is up is kept too. */
    val session: Session = Session(protocol, replaying)
    val lease = AtomicLong(FIRST_LEASE)
    val line = Line(this, pool)

    /** When it last went idle, and when it must be retired if still idle: written before the lease is given back. */
    var idleSince = 0L
    var retireAt = 0L

    /** Ends the link now: an idle connection retired, or one whose exchange the caller left. */
    fun abort() = session.close(Duration.ZERO, EndCode.None)

    override fun toString(): String = "Conn(lease=${lease.load()})"

    companion object {
        const val RETIRED = -1L
        const val FIRST_LEASE = 1L

        fun isIdle(word: Long): Boolean = word >= 0 && word and 1L == 0L

        fun isLent(word: Long): Boolean = word > 0 && word and 1L == 1L
    }
}

/**
 * The connections of one origin. Lock-free: [PoolLimits.maxConnections] [Permits] (one per lent connection), an array
 * of slots, and each connection's lease word. Acquire takes a permit (waiting first come, first served under
 * [PoolLimits.wait]), then the most recently idle connection, else dials one into a free slot.
 */
internal class Pool(
    private val transport: Transport,
    private val settings: HttpSettings,
    private val scope: CoroutineScope,
    /** Test hook: runs at the named points of an acquire and a give-back, on the caller's stack. */
    val pause: (Int) -> Unit = NoPause,
) {
    private val limits = settings.pool
    val clock: Clock = transport.clock

    // What the transport's config observes, read once: a connection of the pool is named only when somebody watches.
    private val observed: Watch = transport.watch()

    private fun watchOfNewConnection(): HttpWatch =
        when (observed) {
            Watch.Off -> HttpWatch.Off
            is Watch.On -> HttpWatch.of(observed, LinkNames.next("h1"))
        }

    private fun retired(
        conn: Conn,
        why: H1RetiredWhy,
    ) = conn.watch.tell(Http1, Level.Info) { link -> H1Retired(link, why) }

    /** What keeps each connection's inputs: its settings' recorder, stamped on the transport's clock, copying into its memory. */
    @OptIn(RecordsRealBytes::class)
    private val replaying: Replaying =
        when (val kept = settings.replay) {
            ReplayKept.Off -> Replaying.Off
            is ReplayKept.In -> Replaying.of(kept.recorder, transport.clock, transport.memory, kept.sent)
        }
    private val permits = Permits(limits.maxConnections)
    private val slots = Array(limits.maxConnections) { AtomicReference<Slot>(Slot.Vacant) }
    private val life = AtomicInt(OPEN)
    private val reaping = AtomicInt(0)
    private val idleNanos = limits.idleFor.inWholeNanoseconds
    private val lifetimeNanos =
        when (val l = limits.lifetime) {
            Lifetime.Unbounded -> Long.MAX_VALUE
            is Lifetime.Bounded -> l.lifetime.inWholeNanoseconds
        }

    /** How many connections were dialled. */
    val dialled = AtomicLong(0)

    private val late = AtomicLong(0)

    /** How many events came for an attempt already over, and were refused: 0 unless a connection says more than it should. */
    val refusedLate: Long get() = late.load()

    /** An event for an attempt already over was refused. */
    @Suppress("ktlint:standard:backing-property-naming") // `val _ =` drops an answer on purpose
    fun refuseLate() {
        val _ = late.incrementAndFetch()
    }

    val isClosed: Boolean get() = life.load() != OPEN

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
                when (val w = limits.wait) {
                    Deadline.UntilClosed -> permits.acquire()
                    is Deadline.Within -> withTimeoutOrNull(w.duration) { permits.acquire() } ?: return BUSY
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
            val now = clock.now().raw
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
                        into.lent(idle, word + 1, now - idle.idleSince)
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
                        Slot.Vacant -> Conn(this, settings, transport.memory, replaying, now, watchOfNewConnection()).also { dial = it }
                    }
                if (slot.compareAndSet(current, conn)) {
                    dialled.incrementAndFetch()
                    scope.launch(pumpOf(settings.dispatcher)) {
                        try {
                            conn.session.runOn(transport).let { }
                        } finally {
                            linkEnded(conn)
                        }
                    }
                    into.lent(conn, Conn.FIRST_LEASE, FRESH)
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
     * next finds the connection idle instead of dialling another.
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
        val now = clock.now().raw
        var keepFor = idleNanos
        if (keepAlive != NO_KEEP_ALIVE) keepFor = minOf(keepFor, keepAlive - KEEP_ALIVE_MARGIN)
        if (reusable && !isClosed && keepFor > 0 && now - conn.born < lifetimeNanos) {
            conn.idleSince = now
            conn.retireAt = Nanos(now).after(keepFor.nanoseconds).raw
            pause(BEFORE_IDLE)
            if (conn.lease.compareAndSet(lease, lease + 1)) {
                permits.release()
                startReaper()
            }
            return
        }
        retire(conn, lease, if (reusable) H1RetiredWhy.NoRoomToKeep else H1RetiredWhy.NotReusable)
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

    /** Closes idle connections once they reach their retire time, on the transport's clock. */
    private fun startReaper() {
        if (!reaping.compareAndSet(0, 1)) return
        scope.launch {
            val floor = maxOf(idleNanos, MIN_REAP_NANOS)
            while (!isClosed) {
                val now = clock.now().raw
                var next = Nanos(now).after(floor.nanoseconds).raw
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
                    } else if (c.retireAt < next) {
                        next = c.retireAt
                    }
                }
                clock.sleepUntil(Nanos(next))
            }
        }
    }

    /** No more lending; every connection's link is ended by the caller cancelling [scope]. */
    fun close() {
        life.store(CLOSED_STATE)
        for (slot in slots) {
            val c = slot.load()
            if (c is Conn) c.abort()
        }
    }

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

        private const val OPEN = 0
        private const val CLOSED_STATE = 1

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

        val NoPause: (Int) -> Unit = {}
    }
}
