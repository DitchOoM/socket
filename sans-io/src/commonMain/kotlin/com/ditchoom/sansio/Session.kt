package com.ditchoom.sansio

import kotlin.jvm.JvmInline

/**
 * A way to reach one peer. Implemented by socket (tcp, tls, quic stream, …), by wrappers that stack a carrier, and by
 * the test kit.
 */
@ExperimentalSansIoApi
public interface Transport {
    /** Dials one link and pumps [session] over it until that link ends. Answers how it ended; no network outcome is thrown. */
    public suspend fun run(session: Driven): LinkEnd

    /**
     * The one clock this transport's pump reads. A wrapper (a carrier stacked on another transport) returns its inner
     * transport's clock; a chain of transports refuses rungs with different clocks when it is built.
     */
    public val clock: Clock
}

/**
 * The session as a pump sees it: a [Machine] plus what only a pump does. Not implementable outside sans-io; the session
 * (and the kit) make one.
 */
@ExperimentalSansIoApi
public abstract class Driven internal constructor() : Machine {
    /** The link is up: [link] says what it offers, [wake] runs the pump's next turn. The first [onFlush] follows. */
    public abstract fun opened(
        link: LinkInfo,
        wake: LaneWake,
        now: Nanos,
    )

    /** The same session with [carrier] beneath its machine. */
    public abstract fun under(carrier: Carrier): Driven

    /** For a chain of transports: an end before the top machine's first [onFlush] is this attempt's, not the session's. */
    public abstract fun attempt(): Driven
}

/**
 * What a link offers its session. A transport implementer starts from [ByteStream]; what a link can add (message
 * marks kept, capabilities such as stream multiplexing or datagrams, its room) arrives as `with…` functions, add-only.
 */
@ExperimentalSansIoApi
public class LinkInfo private constructor(
    private val id: Int,
) {
    override fun toString(): String = if (id == 0) "LinkInfo.ByteStream" else "LinkInfo($id)"

    public companion object {
        /** An ordered byte stream with no message marks and no capabilities. */
        public val ByteStream: LinkInfo = LinkInfo(0)
    }
}

/** One caller operation, pooled by its protocol client. Also the session's inbox node. */
@ExperimentalSansIoApi
public abstract class Op {
    /** On the lane, inside the session. Library work only: step the machine, record what is owed. */
    public abstract fun run(now: Nanos)

    /** On the lane, once, when the session settles this operation's place. Resume the waiter here; do nothing else. */
    public abstract fun settled(outcome: Outcome)
}

/** How an [Op] ended, in the protocol's own encoding (a reason code, a milestone). */
@ExperimentalSansIoApi
@JvmInline
public value class Outcome(
    public val raw: Long,
)

/** Which link a machine is built for. Closed by construction: the first, or one after an end. */
@ExperimentalSansIoApi
public sealed interface LinkAttempt {
    /** The session's first link. */
    public object First : LinkAttempt {
        override fun toString(): String = "LinkAttempt.First"
    }

    /** Link [number] (two or more), after [previous] ended. */
    public class After(
        public val number: Int,
        public val previous: LinkEnd,
    ) : LinkAttempt {
        override fun toString(): String = "LinkAttempt.After($number, $previous)"
    }
}

/** Why a session stopped running: closed by us, or the reconnect plan gave up after [last]. */
@ExperimentalSansIoApi
public class SessionClosed(
    public val last: LinkEnd,
) {
    override fun toString(): String = "SessionClosed($last)"
}

/** Decides, after a link ended, whether and when to dial again. Pure, over values; runs on the lane. */
@ExperimentalSansIoApi
@MustUseReturnValues
public fun interface ReconnectDecide {
    /** [end] is how link number [attempt] ended at [now]. */
    public fun decide(
        end: LinkEnd,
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
