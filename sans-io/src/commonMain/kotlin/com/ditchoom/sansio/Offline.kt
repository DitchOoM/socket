package com.ditchoom.sansio

import kotlin.concurrent.atomics.AtomicReference
import kotlin.coroutines.Continuation
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.startCoroutine
import kotlin.jvm.JvmInline
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/** When a queued [Op] or a [SessionStore] wants the lane again while there is no link: at a time, or [Never]. */
@ExperimentalSansIoApi
@JvmInline
public value class Due private constructor(
    internal val raw: Long,
) {
    /** Branches on the answer. A thin shim: the encoding is read by non-inline members. */
    public inline fun <R> fold(
        never: () -> R,
        at: (time: Nanos) -> R,
    ): R = if (isNever()) never() else at(time())

    @PublishedApi
    internal fun isNever(): Boolean = raw == NEVER

    @PublishedApi
    internal fun time(): Nanos = Nanos(raw)

    override fun toString(): String = fold({ "Due.Never" }, { "Due.at(${it.raw})" })

    public companion object {
        internal const val NEVER: Long = Long.MAX_VALUE

        /** Nothing is due: no timer is kept for this. */
        public val Never: Due = Due(NEVER)

        /** Due once the clock reads [time], which must be later than the pass that answers it (see [DueNotAhead]). */
        public fun at(time: Nanos): Due = Due(time.raw.coerceIn(0L, NEVER - 1))
    }
}

/**
 * An [Op] or a [SessionStore] answered a [due] that is not after the pass it answered in ([now]): a mistake of the protocol, which taken
 * at its word would be asked for ever. Nothing is lost by it: what is queued stays queued, and whoever answered it is asked again
 * [OVERDUE_AGAIN] later. The transport is told ([Transport.misused]): a real one goes on, and the session tells its observers
 * ([DueMissed]); the test kit's throws this, so the test fails.
 */
@ExperimentalSansIoApi
public class DueNotAhead(
    public val due: Nanos,
    public val now: Nanos,
) : IllegalStateException() {
    public companion object {
        /** How long after a time that was not ahead the one who answered it is asked again. */
        public val OVERDUE_AGAIN: Duration = 1.seconds
    }
}

/** What an observer sees of a [DueNotAhead]: the time answered, and when. A [Level.Warning] fact. */
@ExperimentalSansIoApi
public class DueMissed internal constructor(
    override val at: Where.Session,
    public val due: Nanos,
    public val now: Nanos,
) : Fact(),
    SessionObserved {
    override val level: Level get() = Level.Warning

    override fun write(out: FactWriter) {
        out.put("due", due.raw)
        out.put("now", now.raw)
    }
}

/** [Session.reserve] was given an [Op] that was cancelled while queued: the lane may still be telling it so. Make a new one. */
@ExperimentalSansIoApi
public class CancelledOpReused : IllegalStateException()

/** The answer of [Session.cancelQueued]. */
@ExperimentalSansIoApi
public sealed interface QueuedCancel {
    /** The operation is given up: it never runs on a link, and none of its results is told. */
    public object Cancelled : QueuedCancel {
        override fun toString(): String = "QueuedCancel.Cancelled"
    }

    /** Too late: the lane ran it, or its place was decided already (settled, ended, cancelled before). */
    public object LaneWasFaster : QueuedCancel {
        override fun toString(): String = "QueuedCancel.LaneWasFaster"
    }
}

/**
 * One append an operation waits for: what [Session.storing] answers and the store settles once ([Session.stored]). A number no
 * other append of the session ever has, so a late completion never answers for a later append, of the same operation or of the
 * next one in its place.
 */
@ExperimentalSansIoApi
@JvmInline
public value class StorePlace(
    public val raw: Long,
)

/**
 * Where a session's protocol keeps its operations beyond the process, as the lane sees it: the end of a pass, and nothing else.
 * What is appended, and under which key, is between the protocol and its store; the session knows neither.
 *
 * One append, in an offline pass or on a link:
 * 1. On the lane, the operation takes a place ([Session.storing]) and hands the store its record, with a share of its bytes that
 *    the store owns and closes.
 * 2. The pass ends: [endOfPass] commits everything appended in it together.
 * 3. The store settles the place from any thread ([Session.stored]), and the lane tells the operation ([Op.stored]).
 *
 * An app implements this interface (its own store), so it is open to implementers with no opt-in; a member added later has a default body.
 */
@ExperimentalSansIoApi
@MustUseReturnValues
public interface SessionStore {
    /**
     * A pass of the lane is over: commit what was appended in it (the group commit). Called once for every pass, offline or on a
     * link, also when nothing was appended, and once more when the session has ended. Never suspends, never blocks.
     *
     * This is also where a protocol looks after the operations a link ran and did not settle before it broke. They are the protocol's
     * from [Op.run] until it settles them ([Session.settle], here too), and [Op.offline] is never asked of them; those no link has run
     * are never the store's to look after. So each held operation has one keeper: queued, [Op.offline]; ran, this.
     *
     * In MQTT: a QoS 1 publish was written, and the link broke before its PUBACK. It ran, so no pass asks it: the protocol keeps it
     * among its unacknowledged ones to send again, and when its expiry comes with no link, it is settled here. A publish that waited
     * in the queue all along is asked [Op.offline] instead, also when a link was up and broke before it took it.
     *
     * Answers when it wants another pass though nothing else happens (to try a failed commit again, or for the expiry of those
     * operations): later than [now], or [Due.Never].
     */
    public fun endOfPass(now: Nanos): Due

    /** Keeps nothing. */
    public object None : SessionStore {
        override fun endOfPass(now: Nanos): Due = Due.Never

        override fun toString(): String = "SessionStore.None"
    }
}

/** One wake asked of a [Clock] ([Clock.wakeAt]). */
@ExperimentalSansIoApi
public fun interface OneShot {
    /** Drops the wake if it has not been made yet. Any thread, any number of times. */
    public fun cancel()

    public companion object {
        /** Nothing to drop. */
        public val None: OneShot = OneShot { }
    }
}

/** The wake of a clock that can only sleep: a coroutine sleeps until the time, and wakes unless cancelled meanwhile. */
internal class SleepingShot(
    clock: Clock,
    time: Nanos,
    on: CoroutineContext,
    wake: LaneWake,
) : OneShot {
    private val target = AtomicReference(wake)

    init {
        suspend { clock.sleepUntil(time) }.startCoroutine(
            Continuation(on) { slept -> if (slept.isSuccess) target.load().wake() },
        )
    }

    override fun cancel() = target.store(Dropped)

    private object Dropped : LaneWake {
        override fun wake() = Unit
    }
}
