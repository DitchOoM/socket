package com.ditchoom.outcome

/**
 * Marks what only the author of a protocol implements: a [Failure] of its own. An app that only calls the library never needs it.
 *
 * ```kotlin
 * @OptIn(ProtocolAuthor::class)
 * class BankFailure(val step: String, val why: Failure) : Failure {
 *     override val kind: FailureKind get() = why.kind
 * }
 * ```
 */
@RequiresOptIn("A failure family belongs to a protocol: implement it for a protocol of your own.")
@Retention(AnnotationRetention.BINARY)
@Target(AnnotationTarget.CLASS)
public annotation class ProtocolAuthor

/**
 * Why a call did not do what it was asked. Ask [kind] first: what to do and what to say, the same eleven words for every module. The exact
 * failure under it has the fields: match it where you need them.
 *
 * Each module has one sealed family of its own under this ([End] is the shared one: a stream, a direction or a link is over), nested coarse to
 * fine. Every leaf is final, holds plain data, and prints its full path and code in `toString()`.
 *
 * Whether something may have happened already is not here: the result of the call says it (`NotSent`, `NoResponse`, `SentNoAck`,
 * `AppendFailed`).
 */
@SubclassOptInRequired(ProtocolAuthor::class)
public interface Failure {
    /** What to do about it, and what to say. */
    public val kind: FailureKind
}

/**
 * Why a dial made no link, where a later dial may be answered otherwise, whatever [kind] this answer is: somebody may change the server or this
 * device meanwhile. A session goes on dialing after it, less and less often, and an observer hears a warning, not a problem.
 */
@InternalOutcomeApi
@SubclassOptInRequired(ProtocolAuthor::class)
public interface RefusedDial : Failure

/**
 * The bound of a call passed after [bytesTaken] bytes.
 *
 * A read: the stream is still open and can be read again. A write: 0 says that none of it left, so it may be made again, on this stream while
 * it is open; more says that a part of it may be with the peer, and nothing can follow a part, so the stream is over. A write that was whole on the wire
 * as its bound passed succeeded, and is not answered with this.
 */
@OptIn(ProtocolAuthor::class)
public class DeadlinePassed(
    public val bytesTaken: Long,
) : TransferFailed {
    override val kind: FailureKind get() = FailureKind.tooSlow

    override fun toString(): String = "Failure/DeadlinePassed(bytesTaken=$bytesTaken)"
}

/** Something [what] is full right now: a queue, a flow window, the sender, the packet ids. */
@OptIn(ProtocolAuthor::class)
public class Busy(
    public val what: BusyKind,
) : TrySendFailed,
    SendFailed {
    override val kind: FailureKind get() = FailureKind.busy

    override fun toString(): String = "Failure/Busy(what=$what)"
}

/** A datagram, frame or message of [size] bytes where [max] is the most. */
@OptIn(ProtocolAuthor::class)
public class TooLarge(
    public val size: Long,
    public val max: Long,
) : TrySendFailed,
    SendFailed,
    MessageNotSent {
    override val kind: FailureKind get() = FailureKind.wrongCall

    override fun toString(): String = "Failure/TooLarge(size=$size, max=$max)"
}

/**
 * What the caller asked to send could not be turned into bytes: its encoder or builder threw [cause]. Nothing was sent, the
 * memory it took is back, and the link goes on, so the next write is as good as the one before the failed one. The text names no cause: read [cause].
 */
@OptIn(ProtocolAuthor::class)
public class NotEncoded(
    public val cause: Throwable,
) : WriteFailed {
    override val kind: FailureKind get() = FailureKind.wrongCall

    override fun toString(): String = "Failure/NotEncoded"
}

/** A local choice asked [asked] for [which], where [allowed] is the bound. */
@OptIn(ProtocolAuthor::class)
public class LimitExceeded(
    public val which: Limit,
    public val asked: Long,
    public val allowed: Long,
) : ReadAtLeastFailed {
    override val kind: FailureKind get() = FailureKind.wrongCall

    override fun toString(): String = "Failure/LimitExceeded(which=$which, asked=$asked, allowed=$allowed)"
}

/** [feature] was used and the peer never agreed to it. */
@OptIn(ProtocolAuthor::class)
public class NotNegotiated(
    public val feature: Feature,
) : Failure {
    override val kind: FailureKind get() = FailureKind.declined

    override fun toString(): String = "Failure/NotNegotiated(feature=$feature)"
}
