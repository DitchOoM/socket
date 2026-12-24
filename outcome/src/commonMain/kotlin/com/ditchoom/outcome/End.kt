package com.ditchoom.outcome

/**
 * How a stream, a direction of one, or a link ended. Not every end is an error (`PeerFinished` is the normal one), and
 * most are half-closes: the other direction may still be open. `readEach` and `receiveEach` return it; `close()` stays
 * the verb and its result is [WeClosed]. Three groups, all sealed and frozen: who ended it ([ByPeer], [ByUs]), or nobody
 * did ([Broke]). Growth goes through the open kinds ([LossKind], [FrameKind]) and the protocols' own [Violated] types,
 * never a new leaf. A bug is not an outcome of the network: code on our side that threw ends everything waiting with
 * [Threw], never with a clean end.
 *
 * The tree's third branch, called "Ended" in the design, is this type.
 */
public sealed interface End : Failure {
    /** The peer ended it. */
    public sealed interface ByPeer : End

    /** This side ended it. */
    public sealed interface ByUs : End

    /** Nobody chose it: the path below, the bytes, one of our own bounds, or a bug broke it. */
    public sealed interface Broke : End

    /** The peer finished in order: TCP FIN, END_STREAM, a QUIC FIN. */
    public object PeerFinished : ByPeer {
        override fun toString(): String = "Failure/End/ByPeer/PeerFinished"
    }

    /** The peer closed with [code] and [reason]: a WebSocket Close, MQTT DISCONNECT, GOAWAY, CONNECTION_CLOSE. */
    public class PeerClosed(
        public val code: EndCode,
        public val reason: PeerReason,
    ) : ByPeer {
        override fun toString(): String = "Failure/End/ByPeer/PeerClosed(code=${code.describe()}, reason=$reason)"
    }

    /** The peer reset it with [code]: a transport with no reset code ([EndCode.None]), RST_STREAM, RESET_STREAM, STOP_SENDING. */
    public class PeerReset(
        public val code: EndCode,
    ) : ByPeer {
        override fun toString(): String = "Failure/End/ByPeer/PeerReset(code=${code.describe()})"
    }

    /** This side finished in order. */
    public object WeFinished : ByUs {
        override fun toString(): String = "Failure/End/ByUs/WeFinished"
    }

    /** This side closed with [code]. The result of `close()`. */
    public class WeClosed(
        public val code: EndCode,
    ) : ByUs {
        override fun toString(): String = "Failure/End/ByUs/WeClosed(code=${code.describe()})"
    }

    /** This side reset it with [code]. */
    public class WeReset(
        public val code: EndCode,
    ) : ByUs {
        override fun toString(): String = "Failure/End/ByUs/WeReset(code=${code.describe()})"
    }

    /**
     * There was a link and it went away, or cannot be read on, for [why]; neither side ended it in order. [cause] is the failure that ended
     * it, where there was one that is no [End] itself: a file's read that failed, a full lane. [retry] is what dialing again
     * promises: what the [cause] says ([LossCause.redial], [FailureFacts.Retry.Transient] for none), or, with no cause to say it,
     * [FailureFacts.Retry.NotAsIs] when the peer said that it will refuse again ([refusedForGood]: a TLS alert about our
     * certificate). No [why] says so by its number.
     */
    public class Lost private constructor(
        public val why: LossKind,
        public val cause: LossCause,
        public val retry: FailureFacts.Retry,
    ) : Broke {
        public constructor(why: LossKind, cause: LossCause = LossCause.Unnamed) : this(why, cause, cause.redial)

        override fun toString(): String =
            when (cause) {
                LossCause.Unnamed ->
                    if (retry === FailureFacts.Retry.NotAsIs) {
                        "Failure/End/Broke/Lost(why=$why, refusedForGood)"
                    } else {
                        "Failure/End/Broke/Lost(why=$why)"
                    }
                is LossCause.Failed -> "Failure/End/Broke/Lost(why=$why, cause=${cause.failure})"
            }

        public companion object {
            /** A link the authenticated peer ended for a reason that stays the same on every try. */
            @InternalOutcomeApi
            public fun refusedForGood(why: LossKind): Lost = Lost(why, LossCause.Unnamed, FailureFacts.Retry.NotAsIs)
        }
    }

    /**
     * The peer broke a rule of its protocol and the link was closed for it. Layered, never collapsed: this level, then
     * a sealed type per protocol (`H3Violation`...), then a category (`Framing`, `Settings`...), then the exact leaf.
     * Every leaf carries the [code] the link was closed with and the [spec] it comes from. Data-free leaves are
     * singletons. Implement [path] as the constant `Protocol/Category/Leaf` and print [render] from `toString()`, so a
     * log line always names the whole path.
     */
    public interface Violated :
        Broke,
        Evidenced {
        /** What the link was closed with: H2 PROTOCOL_ERROR, WebSocket 1002, MQTT 0x81. */
        public val code: WireCode

        /** The rule's place in the specification. */
        public val spec: SpecRef

        /** The kind of frame it was found in; [FrameKind.None] when it is not in a frame. */
        public val at: FrameKind

        /** The layers below [Violated], `Protocol/Category/Leaf`, a constant. */
        public val path: String

        /** The offending bytes, bounded and owned; [Evidence.None] where there are none. */
        override val evidence: Evidence
    }

    /** The stream ended inside a frame of kind [at]: [receivedBytes] of [expectedBytes] arrived. */
    public class Truncated(
        public val at: FrameKind,
        public val expectedBytes: Long,
        public val receivedBytes: Long,
    ) : Broke {
        override fun toString(): String = "Failure/End/Broke/Truncated(at=$at, expectedBytes=$expectedBytes, receivedBytes=$receivedBytes)"
    }

    /** A byte or count bound, [which], passed [bound] where the peer cannot be held to it. */
    public class Overrun(
        public val which: Limit,
        public val bound: Long,
    ) : Broke {
        override fun toString(): String = "Failure/End/Broke/Overrun(which=$which, bound=$bound)"
    }

    /**
     * Code on our side (a protocol machine, a carrier or pump, or the app's own handler run inside the session) threw
     * unexpectedly and took the link down: a bug here, where [Violated] is the peer breaking the protocol. [cause] is what
     * it threw; whoever runs the session has it thrown as well. Cancellation is not this.
     */
    public class Threw(
        public val cause: Throwable,
    ) : Broke {
        override fun toString(): String = "Failure/End/Broke/Threw(cause=${cause::class.simpleName})"
    }
}

/** What is known of the failure behind an [End.Lost]. */
public sealed interface LossCause {
    /** What dialing again promises after this cause: what [End.Lost.retry] is, unless the peer refused for good. */
    public val redial: FailureFacts.Retry

    /** Nothing but the [LossKind] is known, or it says all there is. */
    public object Unnamed : LossCause {
        override val redial: FailureFacts.Retry get() = FailureFacts.Retry.Transient

        override fun toString(): String = "LossCause.Unnamed"
    }

    /**
     * The call that ended it failed with [failure], which is no [End]: the type has two leaves, one for each branch of [Failure] that
     * is not an end, so a cause cannot hold an end, and a loss takes its [redial] from what its cause says, in this one place.
     */
    public sealed interface Failed : LossCause {
        /** The failure that ended it. */
        public val failure: Failure

        public companion object {
            /** [failure] as a cause, taking its advice on dialing again from its facts when it has them. */
            public operator fun invoke(failure: Unavailable): Failed = ByUnavailable(failure)

            /** [failure] as a cause: what cannot work as sent is not dialed again, unless its facts say that another network may answer. */
            public operator fun invoke(failure: Rejected): Failed = ByRejected(failure)
        }
    }

    /**
     * The call failed with [failure], which might work later: [redial] is what [failure] itself says of dialing again,
     * [FailureFacts.Retry.NotAsIs] or [FailureFacts.Retry.Transient].
     */
    public class ByUnavailable(
        override val failure: Unavailable,
    ) : Failed {
        @OptIn(InternalOutcomeApi::class)
        override val redial: FailureFacts.Retry
            get() =
                if (failure.redialAdvice === FailureFacts.Retry.NotAsIs) FailureFacts.Retry.NotAsIs else FailureFacts.Retry.Transient

        override fun toString(): String = "LossCause.Failed($failure)"
    }

    /**
     * The call failed with [failure], which cannot work as sent: [redial] is [FailureFacts.Retry.NotAsIs], or
     * [FailureFacts.Retry.OnNetworkChange] when [failure] says that of itself.
     */
    public class ByRejected(
        override val failure: Rejected,
    ) : Failed {
        @OptIn(InternalOutcomeApi::class)
        override val redial: FailureFacts.Retry get() = failure.redialAdvice

        override fun toString(): String = "LossCause.Failed($failure)"
    }
}

/** An [Unavailable] read back from a recording: no facts of its own, but the [advice] on dialing again the live one gave. */
@InternalOutcomeApi
public interface ReplayedUnavailable : Unavailable {
    /** What the live failure said of dialing again. */
    public val advice: FailureFacts.Retry
}

/** A [Rejected] read back from a recording: no facts of its own, but the [advice] on dialing again the live one gave. */
@InternalOutcomeApi
public interface ReplayedRejected : Rejected {
    /** What the live failure said of dialing again. */
    public val advice: FailureFacts.Retry
}

/**
 * What dialing again after this promises: [FailureFacts.Retry.OnNetworkChange] when its own facts, or what a recording kept of them, say
 * so, else [FailureFacts.Retry.NotAsIs]. A rejection promises no more than that, whatever else its facts say.
 */
@InternalOutcomeApi
public val Rejected.redialAdvice: FailureFacts.Retry
    get() {
        val said =
            when (this) {
                is FailureFacts -> retry
                is ReplayedRejected -> advice
                else -> FailureFacts.Retry.NotAsIs
            }
        return if (said === FailureFacts.Retry.OnNetworkChange) said else FailureFacts.Retry.NotAsIs
    }

/** What dialing again after this promises, as far as it says: its own facts, or what a recording kept of them. */
@InternalOutcomeApi
public val Unavailable.redialAdvice: FailureFacts.Retry
    get() =
        when (this) {
            is FailureFacts -> retry
            is ReplayedUnavailable -> advice
            else -> FailureFacts.Retry.Transient
        }

/** The log line of a [End.Violated]: the full path, the code, the spec reference and the evidence size. */
public fun End.Violated.render(): String =
    "Failure/End/Broke/Violated/$path(code=${code.describe()}, spec=$spec, at=$at, evidence=$evidence)"

/**
 * The text a peer sent with an end (a WebSocket close reason, a QUIC reason phrase, an MQTT 5 reason string), for logs:
 * branch on the typed code beside it. An untrusted peer's text is bounded: [of] keeps at most [MAX_CHARS] characters and
 * says how many there were.
 */
public sealed interface PeerReason {
    /** The peer sent no text. */
    public object None : PeerReason {
        override fun toString(): String = "None"
    }

    /** The first [text] characters of what the peer sent, [originalLength] of them in all. */
    public class Text internal constructor(
        public val text: String,
        public val originalLength: Int,
    ) : PeerReason {
        override fun toString(): String =
            if (originalLength > text.length) "Text($text..., originalLength=$originalLength)" else "Text($text)"
    }

    public companion object {
        /** The most characters of a peer's text kept. */
        public const val MAX_CHARS: Int = 256

        /** [None] for no text, else [Text] of at most [MAX_CHARS] characters. */
        public fun of(text: String): PeerReason =
            when {
                text.isEmpty() -> None
                text.length <= MAX_CHARS -> Text(text, text.length)
                else -> Text(text.substring(0, MAX_CHARS), text.length)
            }
    }
}
