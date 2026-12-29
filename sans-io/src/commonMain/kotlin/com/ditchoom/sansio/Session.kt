package com.ditchoom.sansio

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.ByteCount
import com.ditchoom.buffer.bytes
import com.ditchoom.outcome.End
import com.ditchoom.outcome.Failure
import kotlin.concurrent.Volatile
import kotlin.concurrent.atomics.AtomicInt
import kotlin.coroutines.Continuation
import kotlin.coroutines.startCoroutine
import kotlin.coroutines.suspendCoroutine
import kotlin.jvm.JvmInline

/**
 * Where a link's bytes are made: the memory its writes are built in and its codecs encode into, the same memory its
 * transport hands to the operating system, so nothing is copied on the way out. Declared once, here: a [Transport] has
 * it, and so do io's byte links (files, TCP, UDP, QUIC streams) and a WebSocket, each answering its own. There is no
 * process-wide memory: code that encodes takes it from the link it encodes for.
 *
 * A protocol author or a test kit on top of this library implements this interface (every Transport is one), so it is open to implementers with no opt-in; a member added later has a default body.
 */
@ExperimentalSansIoApi
public interface LinkMemory {
    /** Where this link's bytes are made. A wrapper (a carrier stacked on another transport) answers its inner one's. */
    public val memory: BufferFactory
}

/**
 * A way to reach one peer. Implemented by socket (tcp, tls, quic stream, …), by wrappers that stack a carrier, and by
 * the test kit.
 *
 * An app implements this interface (its own link or a fake of one), so it is open to implementers with no opt-in; a member added later has a default body.
 */
@ExperimentalSansIoApi
public interface Transport : LinkMemory {
    /**
     * Dials one link and pumps [session] over it until that link ends. Answers why it is over: an [End] for a link that
     * was up, in the link's own codes; another [Failure] for one that was never made (unreachable, refused, untrusted).
     * No network outcome is thrown. The protocol above reads it in [Machine.onEnd] and gives its session an answer in
     * its own codes.
     */
    public suspend fun run(session: Driven): Failure

    /**
     * The one clock this transport's pump reads. A wrapper (a carrier stacked on another transport) returns its inner
     * transport's clock; a chain of transports refuses rungs with different clocks when it is built.
     */
    public val clock: Clock

    /**
     * What the facts of a session run on this transport show, given what [chosen] it had: a real transport keeps it, a
     * simulated one (`VirtualTransport`) shows everything.
     */
    public fun disclosure(chosen: Disclosure): Disclosure = chosen

    /**
     * Where the facts of a session run on this transport go: its config's `observe` calls ([Watch.Off] by default, one type
     * check at each trace point). A wrapper answers its inner transport's.
     */
    public fun watch(): Watch = Watch.Off

    /**
     * Whether the sessions run on this transport keep every input of their machines in a recorder, to replay them: its config's
     * replay setting ([Replaying.Off] by default: one check at each input, nothing built). A wrapper answers its inner transport's.
     */
    public fun replay(): Replaying = Replaying.Off

    /**
     * Waits for the session's next dial, due at [until] on [clock]: returns then, or earlier when [redial] was told something
     * (arm it, and disarm when this returns) or may return early for no reason; the session looks again. A transport that
     * knows its network overrides this to feed [redial]. The default sleeps until [until] or until the session is closed, so the
     * session redials on its plan alone; the sleep it leaves early runs on, unheard, until [until] or the end of its coroutine.
     */
    public suspend fun idle(
        until: Nanos,
        redial: Redial,
    ) {
        suspendCoroutine { waiter ->
            val once = FirstWord(waiter)
            suspend { clock.sleepUntil(until) }.startCoroutine(Continuation(waiter.context, once::over))
            if (!redial.arm(LaneWake { once.over(Result.success(Unit)) })) once.over(Result.success(Unit))
        }
        redial.disarm()
    }

    /**
     * What tells this transport's observer about the dial [session] is about to make: its link joined to the session, then
     * its start and its end. The session asks before every [run]. The default is [LinkTurn.None]; a transport that has an
     * observer answers a turn that tells, and nothing is allocated when it has none.
     */
    public fun link(session: Driven): LinkTurn = LinkTurn.None

    /**
     * The session's protocol answered a time that had passed, [mistake]. A real transport does nothing: the session goes on, having told
     * its observers. A simulated one throws it, which ends the session with it: a test must fail.
     */
    public fun misused(mistake: DueNotAhead) {
    }
}

/** [to] hears the first of the two that may end a wait: its time, or a ring. */
private class FirstWord(
    private val to: Continuation<Unit>,
) {
    private val said = AtomicInt(0)

    fun over(how: Result<Unit>) {
        if (said.compareAndSet(0, 1)) to.resumeWith(how)
    }
}

/**
 * The session as a pump sees it: a [Machine] plus what only a pump does. Not implementable outside sans-io; the session
 * (and the kit) make one.
 */
@ExperimentalSansIoApi
public abstract class Driven internal constructor() : Machine {
    /** The session this runs, as its facts name it. */
    public abstract val at: Where.Session

    /** The dial under way, as the transport answered it ([Transport.link]); [LinkTurn.None] between dials. */
    public abstract val turn: LinkTurn

    /**
     * The link is up, and the pump is about to call [opened]: returns once the session's lane is the link's. While there is no link
     * the session runs offline passes ([Op.offline]); one that runs now ends first, which it does without waiting for anything.
     */
    public abstract suspend fun awaitOpen()

    /**
     * The link is up: [link] says what it offers, [wake] runs the pump's next turn. The first [onFlush] follows.
     *
     * @throws OfflinePassRunning when the pump did not [awaitOpen] and an offline pass runs.
     */
    public abstract fun opened(
        link: LinkInfo,
        wake: LaneWake,
        now: Nanos,
    )

    /**
     * A pump's turn of the session's lane begins: a new pass, counted so the facts made in it carry its number. The lane's
     * thread only, once per turn, before anything else of the turn: one plain increment.
     */
    public open fun passBegan() {}

    /** What the windows of the session's flows bring that nobody has read ([MachineFactory.unread]). */
    @InternalSansIoApi
    public abstract val unread: Unread

    /** The pump's word on what its link moves, passed to whoever watches the session ([Session.watchMoves]). */
    @InternalSansIoApi
    public abstract val moves: LinkMoves

    /** The same session with [carrier] beneath its machine. */
    public abstract fun under(carrier: Carrier): Driven

    /** The same session, where its protocol's own transport hands it to the one it was given: a recording is made here, above what carries it. */
    internal abstract fun handedOn(): Driven

    /**
     * For a chain of transports: one rung's try. An end before the session's own machine is reached (a carrier's
     * handshake refused or silent) is this attempt's, and the chain moves on to its next rung.
     */
    public abstract fun attempt(): Driven

    /**
     * For whoever dials: [abandon] is woken, on any thread, when the session is closed before the link of this dial has reached its
     * machine, and at once when it was already. Nobody is left to say goodbye to, so [Transport.run] gives the dial up and answers.
     * Call it when a dial begins; the last one set counts.
     */
    public abstract fun whenAbandoned(abandon: LaneWake)

    /**
     * Whether the session was closed while the dial under way has no link: a transport that makes several links in one dial (a chain's next
     * rung, a second connection) makes no further one. Any thread.
     */
    public abstract fun isAbandoned(): Boolean

    /** Whether the link this driven last opened reached the session's own machine. */
    internal abstract fun reachedTop(): Boolean
}

/**
 * One caller operation, pooled by its protocol client. Also the session's inbox node.
 *
 * It holds a place from [Session.reserve] until exactly one of these ends it, whatever races what:
 * - the protocol settles it ([Session.settle]): [released], then [settled];
 * - the caller cancels it while it is queued ([Session.cancelQueued]): [released], and [cancelled] on the lane;
 * - the caller abandons it before it was submitted ([Session.abandon]): [released];
 * - the session ends: [released], then [ended].
 *
 * While no link is up the lane runs offline passes: it asks each queued operation once what becomes of it ([offline]), again when
 * the time it named comes or its store answered ([stored]), and ends the pass at the session's store ([SessionStore.endOfPass]). An
 * operation that does not settle itself runs on the next link, in the order submitted.
 *
 * What happens when things meet:
 * - **A link comes up in the middle of a pass.** The pass finishes: every operation it took is asked and its commit is made. Then the
 *   link's first turn runs what is still queued. What settled in the pass never reaches the link; what stayed queued reaches it once.
 *   An operation whose append is not settled yet runs all the same: the link does not wait for the store, and [stored] is told later.
 * - **An operation is cancelled while its append is not finished.** The cancel wins at once. Its memory is given back (the store
 *   closes its own share when it is done), the store's answer is not told, and [cancelled] runs on the lane, after the append was
 *   handed over: a removal appended there comes after the record it removes. A process that dies before that commit finds the
 *   operation in its store again.
 * - **The session closes, its plan gives up, or its scope is cancelled** (a cancel is a graceful end, not an abort). One last pass asks
 *   what is new or due, then every place still held is [ended], cancelled ones are told, and the store commits once more. Appends the
 *   store has not answered are not waited for; their answers are superseded. An operation that is [ended] with a record in the store
 *   is still in the store. After a bug ([com.ditchoom.outcome.End.Threw]) there is no last pass.
 */
@ExperimentalSansIoApi
public abstract class Op {
    /** Whether it can hold a place (again). Written before [cancelled] and before [Session.cancelQueued] answers. */
    @Volatile
    internal var use: OpUse = OpUse.Free

    /**
     * The bytes this operation holds to send. From its placing until the session's lane runs it they count toward [Limits.maxQueuedSendBytes], and
     * [Session.reserve] answers full to one that would pass it; with a link up the lane runs it at once, and the count ends there. Read once,
     * as it is placed. Zero unless overridden: an operation that says nothing is bounded by [Limits.maxInFlightOps] alone.
     */
    public open val sendBytes: ByteCount get() = 0.bytes

    /** On the lane, inside the session. Library work only: step the machine, record what is owed. */
    public abstract fun run(now: Nanos)

    /** On the lane, once, when the session settles this operation's place. Resume the waiter here; do nothing else. */
    public abstract fun settled(outcome: OpResult)

    /**
     * On the lane, once, instead of [settled]: the session ended for good with [end] while this operation held a place
     * (run or not). Resume the waiter here; do nothing else.
     */
    public abstract fun ended(end: Failure)

    /**
     * On the lane, for each milestone short of settling the protocol reports for this operation's place (MQTT QoS 2's
     * PUBREC: Received), in order, before [settled]. Resume a waiter that asked for [milestone], or update a handle; do
     * nothing else. Not called once the caller abandoned the place. Does nothing unless overridden.
     */
    public open fun reached(milestone: OpResult) {
    }

    /**
     * On the lane, while no link is up: what becomes of this queued operation? It settles itself ([Session.settle], which works here
     * for this operation though it never ran), or stays queued and answers when it wants to be asked again ([Due.at]: its expiry, say).
     * It may hand its store a record first ([Session.storing]). Library work only, no waiting.
     *
     * Also asked when the caller abandoned it: a message goes on when its caller stops waiting. A cancel that comes while this runs is
     * carried out when it returns, so what it reads is not given back under its hands. Stays queued, with nothing due, unless overridden.
     *
     * Only for an operation no link has run: a message still in the queue. From [run] on it is the protocol's, also when that link is
     * lost before it is settled (an MQTT publish that was written and not acknowledged): then [SessionStore.endOfPass] is where the
     * protocol looks after it. No operation is asked in both places, and none in neither.
     *
     * What a pass costs follows what is new, answered or due in it, not what is queued: ten thousand queued operations of which one is
     * due are one call of this.
     */
    public open fun offline(now: Nanos): Due = Due.Never

    /**
     * On the lane, offline or on a link: the store settled the append of this operation as [how]. Asked [offline] again after it in an
     * offline pass, so a queued operation that cannot be kept can settle itself there. Also told when the caller abandoned it.
     */
    public open fun stored(
        how: Settlement,
        now: Nanos,
    ) {
    }

    /**
     * On the lane, once, after [Session.cancelQueued] answered [QueuedCancel.Cancelled]: append its removal, if it was appended. Its
     * slot is still its own. The caller may be in [released] at the same time, so touch nothing that gives back. A cancelled operation
     * is used up: [Session.reserve] refuses it ([CancelledOpReused]), so returning it to a pool shows at its next use, every time.
     */
    public open fun cancelled(now: Nanos) {
    }

    /**
     * Once for each place it held, however that ended and whether or not the caller abandoned it: give back the memory held for the
     * operation. Before [settled] and [ended], so a waiter they resume finds it done. On the lane, or on the thread of the caller that
     * cancelled or abandoned it.
     */
    public open fun released() {
    }

    /**
     * Puts what was asked into [into]: the call as a recording keeps it, so a replay can make it again
     * ([ProtocolSession.replay]). Called on the caller's thread as it reserves the place, only while the session records. An operation that
     * asks nothing a replay needs leaves [into] empty.
     */
    public abstract fun save(into: CallBuilder)
}

/** Whether an [Op] can be placed. */
internal sealed interface OpUse {
    object Free : OpUse

    /** Cancelled while queued: never again. */
    object Spent : OpUse
}

/** How an [Op] went, in the protocol's own encoding (a reason code, a milestone). */
@ExperimentalSansIoApi
@JvmInline
public value class OpResult(
    public val raw: Long,
)

/** Which link a machine is built for. Closed by construction: the first, or one after another. */
@ExperimentalSansIoApi
public sealed interface LinkAttempt {
    /** The session's first link. */
    public object First : LinkAttempt {
        override fun toString(): String = "LinkAttempt.First"
    }

    /** Link [number] (two or more), after [previous] ended. */
    public class After(
        public val number: Int,
        public val previous: Failure,
    ) : LinkAttempt {
        override fun toString(): String = "LinkAttempt.After($number, $previous)"
    }
}

/** Why a session stopped running: closed by us, or the reconnect plan gave up after [last]. */
@ExperimentalSansIoApi
public class SessionClosed(
    public val last: Failure,
) {
    override fun toString(): String = "SessionClosed($last)"
}

/**
 * Decides, after a link ended, whether and when to dial again. Pure, over values; runs on the lane. It gets the
 * whole [Failure]: how the link ended, or why none was made, with the protocol's own code in it.
 * Each protocol ships a default over its spec codes; a peer's reason text is never an input to it.
 */
@ExperimentalSansIoApi
@MustUseReturnValues
public fun interface ReconnectDecide {
    /**
     * [end] is why the last link is over, at [now]. [attempt] counts the ends in a row since a link last stayed up for
     * the plan's `stableAfter`: 1 after a link that lived, more while dials keep failing. An end that is dialed again at a slower pace (a server
     * that was not trusted, one that says the same dial fails again) is counted from the first of its run: other ends before it say
     * nothing about it. Pass [attempt] on as it is to a plan yours is made around.
     */
    public fun decide(
        end: Failure,
        attempt: Int,
        now: Nanos,
    ): ReconnectDecision
}

/** A [ReconnectDecide] answer: give up, or dial again at a time. */
@ExperimentalSansIoApi
@JvmInline
public value class ReconnectDecision private constructor(
    public val raw: Long,
) {
    /** Branches on the answer. A thin shim: the encoding is read by non-inline members. */
    public inline fun <R> fold(
        giveUp: () -> R,
        retryAt: (time: Nanos) -> R,
    ): R = if (isGiveUp()) giveUp() else retryAt(time())

    @PublishedApi
    internal fun isGiveUp(): Boolean = raw < 0

    @PublishedApi
    internal fun time(): Nanos = Nanos(raw)

    override fun toString(): String = fold({ "ReconnectDecision.GiveUp" }, { "ReconnectDecision.retryAt(${it.raw})" })

    public companion object {
        public val GiveUp: ReconnectDecision = ReconnectDecision(-1)

        /** Dial again at [time]; a time already past means now. */
        public fun retryAt(time: Nanos): ReconnectDecision = ReconnectDecision(time.raw.coerceAtLeast(0))
    }
}

/**
 * A machine with a cheap round trip (PINGREQ, WebSocket ping, HTTP/2 PING). A capability the session looks for.
 *
 * A protocol author or a test kit on top of this library implements this interface (a machine with a cheap round trip), so it is open to implementers with no opt-in; a member added later has a default body.
 */
@ExperimentalSansIoApi
public interface Probe {
    /** Record a probe as owed; [Machine.onFlush] sends it and gives up through [Next.abort] on its own deadline. */
    public fun probe(now: Nanos)
}
