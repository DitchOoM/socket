package com.ditchoom.outcome

/**
 * How a stream, a direction of one, or a link ended. Not every end is an error (`PeerFinished` is the normal one), and
 * most are half-closes: the other direction may still be open. `readEach` and `receiveEach` return it; `close()` stays
 * the verb and its result is [WeClosed]. Three groups, all sealed and frozen: who ended it ([ByPeer], [ByUs]), or nobody
 * did ([Broke]). Growth goes through the open kinds ([LossKind], [FrameKind]) and the protocols' own [Violated] types,
 * never a new leaf. A bug is not an outcome of the network: code on our side that threw ends everything waiting with
 * [Threw], never with a clean end.
 *
 * It has a [kind] like every failure. Ask for the ends that are no trouble by name first: [PeerFinished] is [FailureKind.NoConnection], which
 * is right for who wanted more and nothing for who had it all.
 */
@OptIn(ProtocolAuthor::class)
public sealed interface End :
    TransferFailed,
    ReadAllFailed,
    TrySendFailed,
    ReadEachStopped {
    /** The peer ended it. */
    public sealed interface ByPeer : End

    /** This side ended it. */
    public sealed interface ByUs : End {
        override val kind: FailureKind get() = FailureKind.stopped
    }

    /** Nobody chose it: the path below, the bytes, one of our own bounds, or a bug broke it. */
    public sealed interface Broke : End

    /** The peer finished in order: TCP FIN, END_STREAM, a QUIC FIN. */
    public object PeerFinished : ByPeer {
        override val kind: FailureKind get() = FailureKind.noConnection

        override fun toString(): String = "Failure/End/ByPeer/PeerFinished"
    }

    /** The peer closed with [code] and [reason]: a WebSocket Close, MQTT DISCONNECT, GOAWAY, CONNECTION_CLOSE. */
    public class PeerClosed(
        public val code: EndCode,
        public val reason: PeerReason,
    ) : ByPeer {
        /** What the protocol says of its [code]. */
        override val kind: FailureKind get() = code.kind

        override fun toString(): String = "Failure/End/ByPeer/PeerClosed(code=${code.describe()}, reason=$reason)"
    }

    /** The peer reset it with [code]: a transport with no reset code ([EndCode.None]), RST_STREAM, RESET_STREAM, STOP_SENDING. */
    public class PeerReset(
        public val code: EndCode,
    ) : ByPeer {
        /** What the protocol says of its [code]. */
        override val kind: FailureKind get() = code.kind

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
     * it, where there was one: a file's read that failed, a full lane. Its [kind] is the [cause]'s; with no cause it is what [why] says, or
     * [FailureKind.Declined.LoginNeeded] when the proven peer said that it will refuse again ([refusedForGood]: a TLS alert about our
     * certificate).
     */
    public class Lost private constructor(
        public val why: LossKind,
        public val cause: LossCause,
        override val kind: FailureKind,
    ) : Broke {
        public constructor(why: LossKind, cause: LossCause = LossCause.Unnamed) : this(
            why,
            cause,
            when (cause) {
                LossCause.Unnamed -> kindOf(why)
                is LossCause.Failed -> cause.failure.kind
            },
        )

        override fun toString(): String =
            when (cause) {
                LossCause.Unnamed ->
                    if (kind is FailureKind.Declined.LoginNeeded) {
                        "Failure/End/Broke/Lost(why=$why, refusedForGood)"
                    } else {
                        "Failure/End/Broke/Lost(why=$why)"
                    }
                is LossCause.Failed -> "Failure/End/Broke/Lost(why=$why, cause=${cause.failure})"
            }

        public companion object {
            /** A link the authenticated peer ended for a reason that stays the same on every try. */
            @InternalOutcomeApi
            public fun refusedForGood(why: LossKind): Lost = Lost(why, LossCause.Unnamed, FailureKind.loginNeeded)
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

        /** [FailureKind.PeerBroken]: a leaf that is no broken rule of the peer says what it is instead. */
        override val kind: FailureKind get() = FailureKind.peerBroken
    }

    /** The stream ended inside a frame of kind [at]: [receivedBytes] of [expectedBytes] arrived. */
    public class Truncated(
        public val at: FrameKind,
        public val expectedBytes: Long,
        public val receivedBytes: Long,
    ) : Broke {
        override val kind: FailureKind get() = FailureKind.noConnection

        override fun toString(): String = "Failure/End/Broke/Truncated(at=$at, expectedBytes=$expectedBytes, receivedBytes=$receivedBytes)"
    }

    /**
     * A byte or count bound, [which], of [bound] was passed. Its [kind] says who can do something: a bound that the caller of any protocol gives,
     * as [Limit.MessageBytes], or on what this side sends, is [FailureKind.WrongCall]; one a protocol holds what arrives to is
     * [FailureKind.PeerBroken].
     */
    public class Overrun(
        public val which: Limit,
        public val bound: Long,
    ) : Broke {
        override val kind: FailureKind get() = if (which.isOfTheCaller) FailureKind.wrongCall else FailureKind.peerBroken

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
        override val kind: FailureKind get() = FailureKind.unexpected

        override fun toString(): String = "Failure/End/Broke/Threw(cause=${cause::class.simpleName})"
    }
}

/** What is known of the failure behind an [End.Lost]. */
public sealed interface LossCause {
    /** Nothing but the [LossKind] is known, or it says all there is. */
    public object Unnamed : LossCause {
        override fun toString(): String = "LossCause.Unnamed"
    }

    /** The call that ended it failed with [failure], which is no [End.Lost]: a loss behind a loss is the loss it began with. */
    public class Failed private constructor(
        /** The failure that ended it. */
        public val failure: Failure,
    ) : LossCause {
        override fun toString(): String = "LossCause.Failed($failure)"

        public companion object {
            /** [failure] as a cause; for an [End.Lost], its own cause. */
            public operator fun invoke(failure: Failure): LossCause = if (failure is End.Lost) failure.cause else Failed(failure)
        }
    }
}

/**
 * Whether what this link was for can go on over another one. A link that is lost for what passes is that, and one that nobody can say more of
 * than that it is gone; not one whose peer refused us, or was not proven, nor one that was wrong from the start. A file whose writing failed for
 * what nobody can name (a sync that failed, say) is not written to again: what is in it is not known.
 */
@InternalOutcomeApi
public val End.Lost.anotherLinkMayDo: Boolean
    get() =
        when (kind) {
            is FailureKind.Offline, is FailureKind.NoConnection, is FailureKind.TooSlow, is FailureKind.Busy -> true
            is FailureKind.Unexpected -> !why.isOfAFile
            is FailureKind.NotSecure, is FailureKind.NeedsUser, is FailureKind.Declined -> false
            is FailureKind.PeerBroken, is FailureKind.WrongCall, is FailureKind.Stopped -> cause === LossCause.Unnamed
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
