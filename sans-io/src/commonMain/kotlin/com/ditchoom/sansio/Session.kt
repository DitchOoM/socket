package com.ditchoom.sansio

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.outcome.End
import com.ditchoom.outcome.Failure
import kotlin.jvm.JvmInline

/**
 * Where a link's bytes are made: the memory its writes are built in and its codecs encode into, the same memory its
 * transport hands to the operating system, so nothing is copied on the way out. Declared once, here: a [Transport] has
 * it, and so do io's byte links (files, TCP, UDP, QUIC streams) and a WebSocket, each answering its own. There is no
 * process-wide memory: code that encodes takes it from the link it encodes for.
 */
@ExperimentalSansIoApi
public interface LinkMemory {
    /** Where this link's bytes are made. A wrapper (a carrier stacked on another transport) answers its inner one's. */
    public val memory: BufferFactory
}

/**
 * A way to reach one peer. Implemented by socket (tcp, tls, quic stream, …), by wrappers that stack a carrier, and by
 * the test kit.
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
     * knows its network overrides this to feed [redial]. The default sleeps until [until], so the session redials on its
     * plan alone.
     */
    public suspend fun idle(
        until: Nanos,
        redial: Redial,
    ) {
        clock.sleepUntil(until)
    }

    /**
     * What tells this transport's observer about the dial [session] is about to make: its link joined to the session, then
     * its start and its end. The session asks before every [run]. The default is [LinkTurn.None]; a transport that has an
     * observer answers a turn that tells, and nothing is allocated when it has none.
     */
    public fun link(session: Driven): LinkTurn = LinkTurn.None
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

    /** The link is up: [link] says what it offers, [wake] runs the pump's next turn. The first [onFlush] follows. */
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

    /** The same session with [carrier] beneath its machine. */
    public abstract fun under(carrier: Carrier): Driven

    /**
     * For a chain of transports: one rung's try. An end before the session's own machine is reached (a carrier's
     * handshake refused or silent) is this attempt's, and the chain moves on to its next rung.
     */
    public abstract fun attempt(): Driven

    /** Whether the link this driven last opened reached the session's own machine. */
    internal abstract fun reachedTop(): Boolean
}

/**
 * What a link offers its session. A transport implementer starts from [LinkInfo.ByteStream]; what a link can add (message
 * marks kept, capabilities such as stream multiplexing or datagrams, its room) arrives as `with…` functions, add-only.
 */
@ExperimentalSansIoApi
@MustUseReturnValues
public class LinkInfo private constructor(
    /** Which rung of a chain this link is, reported as [SessionState.Live]. */
    public val rung: RungName,
) {
    /** This link, named [name]. */
    public fun withRung(name: RungName): LinkInfo = LinkInfo(name)

    override fun toString(): String = "LinkInfo(${rung.text})"

    public companion object {
        /** An ordered byte stream with no message marks and no capabilities, the [RungName.Single] rung. */
        public val ByteStream: LinkInfo = LinkInfo(RungName.Single)
    }
}

/** One caller operation, pooled by its protocol client. Also the session's inbox node. */
@ExperimentalSansIoApi
public abstract class Op {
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
     * Puts what was asked into [into]: the call as a recording keeps it, so a replay can make it again
     * ([ProtocolSession.replay]). Called on the caller's thread, only while the session records. An operation that asks
     * nothing a replay needs leaves [into] empty.
     */
    public abstract fun save(into: CallBuilder)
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
     * the plan's `stableAfter`: 1 after a link that lived, more while dials keep failing.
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

/** A machine with a cheap round trip (PINGREQ, WebSocket ping, HTTP/2 PING). A capability the session looks for. */
@ExperimentalSansIoApi
public interface Probe {
    /** Record a probe as owed; [Machine.onFlush] sends it and gives up through [Next.abort] on its own deadline. */
    public fun probe(now: Nanos)
}
