package com.ditchoom.sansio

/** Who asked a connection to close: the app, through the connection's own close, or the library, for a reason of its own (an idle connection retired, a protocol broken). */
@ExperimentalSansIoApi
public sealed interface CloseAsker {
    /** What facts print. */
    public val name: String

    /** The app called close or abort. */
    public object App : CloseAsker {
        override val name: String get() = "App"

        override fun toString(): String = name
    }

    /** The library closed it: a pool retired it, a limit was passed, or the peer broke a rule. */
    public object Library : CloseAsker {
        override val name: String get() = "Library"

        override fun toString(): String = name
    }

    /** The connection's owner ended, for the reason [end] says: a scope's block returned or threw, a shutdown or a drain. */
    public class Owner(
        public val end: ScopeEnd,
    ) : CloseAsker {
        override val name: String get() = "Owner(${end.name})"

        override fun toString(): String = name
    }
}

/**
 * What a close waits for before the connection is over. [Immediate] waits for nothing: what was not delivered is lost. The others
 * are the graceful closes, each named by the one thing it waits on, which is what a shutdown that hangs hangs on.
 */
@ExperimentalSansIoApi
public sealed interface CloseWaits {
    /** What facts print. */
    public val name: String

    /** Nothing: the connection is cut now. */
    public object Immediate : CloseWaits {
        override val name: String get() = "Immediate"

        override fun toString(): String = name
    }

    /** A graceful close with nothing owed: it ends as soon as the close is written. */
    public object Nothing : CloseWaits {
        override val name: String get() = "Nothing"

        override fun toString(): String = name
    }

    /** The writes the app made and the link has not taken yet. */
    public object OwedWrites : CloseWaits {
        override val name: String get() = "OwedWrites"

        override fun toString(): String = name
    }

    /** The request or response in flight to end. */
    public object ExchangeInFlight : CloseWaits {
        override val name: String get() = "ExchangeInFlight"

        override fun toString(): String = name
    }

    /** The streams in flight to end, each side finished. */
    public object StreamsInFlight : CloseWaits {
        override val name: String get() = "StreamsInFlight"

        override fun toString(): String = name
    }

    /** The peer to acknowledge every byte and FIN written. */
    public object PeerAcks : CloseWaits {
        override val name: String get() = "PeerAcks"

        override fun toString(): String = name
    }

    /** The peer to end the connection (its own close, or an idle timeout). */
    public object PeerClose : CloseWaits {
        override val name: String get() = "PeerClose"

        override fun toString(): String = name
    }
}
