package com.ditchoom.outcome

/**
 * Why a call did not do what it was asked, answered as what the caller can do next. Exactly three branches, frozen:
 * [Unavailable] (the same call may succeed later), [Rejected] (it cannot succeed as sent) and [End] (the stream, direction
 * or link is over). Nobody outside this module implements [Failure] directly, so a `when` over the three is exhaustive in
 * every module. Every leaf is final, holds plain data, and prints its full path and code in `toString()`.
 */
public sealed interface Failure

/**
 * Might work later: back off and retry the same call. Each module adds ONE sealed parent under it (`HttpUnavailable`...),
 * so this interface is open to the modules above and sealed below them.
 */
public interface Unavailable : Failure

/**
 * Will never work as sent: fix the call. Each module adds ONE sealed parent under it (`HttpRejected`...). One whose facts say
 * [FailureFacts.Retry.OnNetworkChange] will not work on this network: a server whose certificate is not trusted may not be the server asked for.
 */
public interface Rejected : Failure

/** A Read bound passed after [bytesTaken] bytes; the stream is still open and can be read again. */
public class DeadlinePassed(
    public val bytesTaken: Long,
) : Unavailable {
    override fun toString(): String = "Failure/Unavailable/DeadlinePassed(bytesTaken=$bytesTaken)"
}

/** Something [what] is full right now: a queue, a flow window, the sender, the packet ids. */
public class Busy(
    public val what: BusyKind,
) : Unavailable {
    override fun toString(): String = "Failure/Unavailable/Busy(what=$what)"
}

/** A datagram, frame or message of [size] bytes where [max] is the most. */
public class TooLarge(
    public val size: Long,
    public val max: Long,
) : Rejected {
    override fun toString(): String = "Failure/Rejected/TooLarge(size=$size, max=$max)"
}

/**
 * What the caller asked to send could not be turned into bytes: its encoder or builder threw [cause]. Nothing was sent, the
 * memory it took is back, and the link goes on, so the next write is as good as the one before the failed one. The text names no cause: read [cause].
 */
public class NotEncoded(
    public val cause: Throwable,
) : Rejected {
    override fun toString(): String = "Failure/Rejected/NotEncoded"
}

/** A local choice asked [asked] for [which], where [allowed] is the bound. */
public class LimitExceeded(
    public val which: Limit,
    public val asked: Long,
    public val allowed: Long,
) : Rejected {
    override fun toString(): String = "Failure/Rejected/LimitExceeded(which=$which, asked=$asked, allowed=$allowed)"
}

/** [feature] was used and the peer never agreed to it. */
public class NotNegotiated(
    public val feature: Feature,
) : Rejected {
    override fun toString(): String = "Failure/Rejected/NotNegotiated(feature=$feature)"
}
