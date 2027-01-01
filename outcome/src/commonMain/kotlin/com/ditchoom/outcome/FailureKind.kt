package com.ditchoom.outcome

import kotlin.jvm.JvmInline
import kotlin.time.Duration

/**
 * What to do about a [Failure], and what to say: the first thing an app asks of one. Eleven, closed for good, so a `when` over them needs no
 * `else` and keeps covering every failure of every module:
 *
 * ```kotlin top
 * fun textFor(kind: FailureKind) = when (kind) {
 *     is FailureKind.Offline -> "You are offline"
 *     is FailureKind.NoConnection -> "Cannot reach the server"
 *     is FailureKind.TooSlow -> "This takes too long"
 *     is FailureKind.Busy -> "Busy. Try again soon"
 *     is FailureKind.NotSecure -> "This network is not safe, or wants you to sign in"
 *     is FailureKind.NeedsUser -> "Please change: ${kind.action}"
 *     is FailureKind.Declined.LoginNeeded -> "Please log in again"
 *     is FailureKind.Declined -> "Not available"
 *     is FailureKind.PeerBroken -> "The server has a problem"
 *     is FailureKind.Stopped -> ""
 *     is FailureKind.WrongCall, is FailureKind.Unexpected -> "Something went wrong in the app"
 * }
 * ```
 *
 * `pleaseChange` is the app's own: a `when` over `kind.action`, with an `else`, because [UserAction] is an open set. Do not print the action as it is.
 *
 * **Every kind is a type: ask with `is`.** What is new in a later release is a finer case under one of the eleven, as [Declined.LoginNeeded]
 * is one now, or a value ([UserAction], [Wait.AtLeast]). An `is NoConnection` of today stays true for every finer case of it, and who lists
 * finer cases only must write the kind they are under as well: without it the `when` does not compile.
 *
 * **The order counts.** `is Declined.LoginNeeded` must stand before `is Declined`: the other way round it compiles without a warning, and nobody is
 * ever asked to log in. **An end has a kind too.** A link that the server finished in order is `End.PeerFinished`, and its kind is [NoConnection]: ask for
 * `End.PeerFinished` before you ask for the kind, or a perfect download is shown as "Cannot reach the server".
 *
 * [retry] is computed from it. What it never says is whether something may have happened already: two failures of one kind can be a request
 * that never left and one that the server carried out. The result says that (`NotSent` or `NoResponse`, `SentNoAck`, `AppendFailed`), so ask the
 * result first where doing it twice does harm.
 *
 * Who makes a failure takes the kind's value, in small letters: `FailureKind.noConnection`, `FailureKind.busy(wait)`. Do not compare with one:
 * a finer case is not equal to it.
 *
 * For the author of a new failure, the first "yes" wins:
 * 1. Did this side end it on purpose? [Stopped]
 * 2. Is it a bug, or has nobody named it? [Unexpected]
 * 3. Is the call itself wrong, whatever the other side or the disk holds? [WrongCall] ("not found" is no such thing: it is [Declined])
 * 4. Is it not proven who answers? [NotSecure]
 * 5. Can we name what a person must change here? [NeedsUser]
 * 6. Was somebody who may decide asked, and said no: the server, the system, your own check? [Declined]
 * 7. Did the other side break a rule? [PeerBroken]
 * 8. Is something full? [Busy]
 * 9. Does this device say that it has no network? [Offline]
 * 10. Is there no connection? [NoConnection]
 * 11. Did a time limit pass on a live connection? [TooSlow]
 *
 * A failure that holds another one has the kind of what it holds, unless trying again does harm: then a kind that invites no other try.
 */
public sealed interface FailureKind {
    // None of these has a companion object: `kind == FailureKind.NoConnection` must not compile, since it would be false for ever.

    /** There is no network that this app may use now. Only where the device itself says so. */
    public sealed interface Offline : FailureKind

    /**
     * No connection to the other side, or it is gone, and nobody knows whose fault that is: refused, no such host, no answer to the connect, a
     * link that was lost, and also the peer's goodbye where more was wanted.
     */
    public sealed interface NoConnection : FailureKind

    /** Connected, and the answer did not come in time. The other side may have done the work already. */
    public sealed interface TooSlow : FailureKind

    /** Something is full now, here or there; [wait] is what was said of when to ask again. */
    public sealed interface Busy : FailureKind {
        public val wait: Wait
    }

    /**
     * The other side is not proven to be who it should be: a certificate that is not trusted, which may also be the login page of this network,
     * or a clock that is wrong. Nothing was sent to it.
     */
    public sealed interface NotSecure : FailureKind

    /** A person must change something first: [action]. */
    public sealed interface NeedsUser : FailureKind {
        public val action: UserAction
    }

    /** Somebody who may decide was asked and said no: the server, the system, a file system, your own check. An ordinary 404 is this. */
    public sealed interface Declined : FailureKind {
        /** It wants a login, or a newer one: a token, a client certificate. */
        public sealed interface LoginNeeded : Declined
    }

    /** The other side does not work right: it broke its protocol, or its answer makes no sense. */
    public sealed interface PeerBroken : FailureKind

    /**
     * The call cannot work as it was made: change it, or its limits. Not always a bug: a text that a person typed as a URL, and an answer
     * that is larger than your own limit, are this too, so a server can cause it.
     */
    public sealed interface WrongCall : FailureKind

    /** This side ended it: closed, shut down, cancelled. Nothing is wrong. */
    public sealed interface Stopped : FailureKind

    /** A bug, or an error that nobody has named yet. Report it. */
    public sealed interface Unexpected : FailureKind

    /** The values, for who makes a failure. To ask a failure for its kind, use the types: `kind is FailureKind.NoConnection`. */
    public companion object {
        /** An [Offline]. */
        public val offline: Offline get() = Plain.Offline

        /** A [NoConnection], and no finer word for it. */
        public val noConnection: NoConnection get() = Plain.NoConnection

        /** A [TooSlow]. */
        public val tooSlow: TooSlow get() = Plain.TooSlow

        /** A [Busy], and nobody said for how long. */
        public val busy: Busy get() = Plain.Busy.Unstated

        /** A [Busy], with what was said of when to ask again. */
        public fun busy(wait: Wait): Busy = Plain.Busy(wait)

        /** A [NotSecure]. */
        public val notSecure: NotSecure get() = Plain.NotSecure

        /** A [NeedsUser], who must change [action]. */
        public fun needsUser(action: UserAction): NeedsUser = Plain.NeedsUser(action)

        /** A [Declined]: it said no, and no login helps. */
        public val declined: Declined get() = Plain.Declined

        /** A [Declined.LoginNeeded]. */
        public val loginNeeded: Declined.LoginNeeded get() = Plain.LoginNeeded

        /** A [PeerBroken]. */
        public val peerBroken: PeerBroken get() = Plain.PeerBroken

        /** A [WrongCall]. */
        public val wrongCall: WrongCall get() = Plain.WrongCall

        /** A [Stopped]. */
        public val stopped: Stopped get() = Plain.Stopped

        /** An [Unexpected]. */
        public val unexpected: Unexpected get() = Plain.Unexpected
    }
}

/**
 * Each kind without a finer word. Nobody outside can name one, and that is why the kinds can grow: a `when` that lists the finer cases of a
 * kind still misses its plain one, and does not compile until it says `is` of the kind.
 */
internal object Plain {
    object Offline : FailureKind.Offline {
        override fun toString(): String = "Offline"
    }

    object NoConnection : FailureKind.NoConnection {
        override fun toString(): String = "NoConnection"
    }

    object TooSlow : FailureKind.TooSlow {
        override fun toString(): String = "TooSlow"
    }

    class Busy(
        override val wait: Wait,
    ) : FailureKind.Busy {
        override fun equals(other: Any?): Boolean = other is Plain.Busy && other.wait == wait

        override fun hashCode(): Int = wait.hashCode()

        override fun toString(): String = "Busy($wait)"

        companion object {
            val Unstated = Busy(Wait.Unstated)
        }
    }

    object NotSecure : FailureKind.NotSecure {
        override fun toString(): String = "NotSecure"
    }

    class NeedsUser(
        override val action: UserAction,
    ) : FailureKind.NeedsUser {
        override fun equals(other: Any?): Boolean = other is Plain.NeedsUser && other.action == action

        override fun hashCode(): Int = action.hashCode()

        override fun toString(): String = "NeedsUser($action)"
    }

    object Declined : FailureKind.Declined {
        override fun toString(): String = "Declined"
    }

    object LoginNeeded : FailureKind.Declined.LoginNeeded {
        override fun toString(): String = "Declined.LoginNeeded"
    }

    object PeerBroken : FailureKind.PeerBroken {
        override fun toString(): String = "PeerBroken"
    }

    object WrongCall : FailureKind.WrongCall {
        override fun toString(): String = "WrongCall"
    }

    object Stopped : FailureKind.Stopped {
        override fun toString(): String = "Stopped"
    }

    object Unexpected : FailureKind.Unexpected {
        override fun toString(): String = "Unexpected"
    }
}

/** What was said of when to ask again, by something that is full. */
public sealed interface Wait {
    /** Nothing was said. It is no time of ours either: wait as you would after any failure that may pass. */
    public object Unstated : Wait {
        override fun toString(): String = "Unstated"
    }

    /** Not before [time] has passed. */
    public class AtLeast(
        public val time: Duration,
    ) : Wait {
        override fun equals(other: Any?): Boolean = other is AtLeast && other.time == time

        override fun hashCode(): Int = time.hashCode()

        override fun toString(): String = "AtLeast($time)"
    }
}

/** What a person must change on this device or its network. An open set: a later release names more, so a `when` over it has an `else`. */
@JvmInline
public value class UserAction private constructor(
    public val id: Int,
) {
    override fun toString(): String =
        when (this) {
            AllowLocalNetwork -> "AllowLocalNetwork"
            AllowCellular -> "AllowCellular"
            AllowWifi -> "AllowWifi"
            SignInToNetwork -> "SignInToNetwork"
            FreeSpace -> "FreeSpace"
            ChangeSystemPolicy -> "ChangeSystemPolicy"
            else -> "UserAction($id)"
        }

    public companion object {
        /** Let this app reach devices of the local network. */
        public val AllowLocalNetwork: UserAction = UserAction(1)

        /** Let this app use mobile data. */
        public val AllowCellular: UserAction = UserAction(2)

        /** Let this app use Wi-Fi. */
        public val AllowWifi: UserAction = UserAction(3)

        /** Sign in to this network, or to its proxy: not to your service. */
        public val SignInToNetwork: UserAction = UserAction(4)

        /** Free space on the volume, here or on the server that answered "507". */
        public val FreeSpace: UserAction = UserAction(5)

        /** A policy of this system or of who runs it stands in the way (a firewall, a sandbox): there is no switch that an app could name. */
        public val ChangeSystemPolicy: UserAction = UserAction(6)

        /** The action that a recording kept as [id]. */
        @InternalOutcomeApi
        public fun recorded(id: Int): UserAction = UserAction(id)
    }
}

/** Whether, and when, the same call can work. It never says that it is safe to send it twice: the result says that. */
public sealed interface Retry {
    /** After a pause, a longer one each time. */
    public object Soon : Retry {
        override fun toString(): String = "Soon"
    }

    /** After [wait]: the other side said so. */
    public class After(
        public val wait: Duration,
    ) : Retry {
        override fun equals(other: Any?): Boolean = other is After && other.wait == wait

        override fun hashCode(): Int = wait.hashCode()

        override fun toString(): String = "After($wait)"
    }

    /** When the network changes, or after a long pause. */
    public object WhenNetworkChanges : Retry {
        override fun toString(): String = "WhenNetworkChanges"
    }

    /** When a person has changed what [FailureKind.NeedsUser] names. */
    public object AfterUser : Retry {
        override fun toString(): String = "AfterUser"
    }

    /** Never as it is: change the call, log in, or give up. */
    public object NotAsIs : Retry {
        override fun toString(): String = "NotAsIs"
    }
}

/** What trying again can honestly promise after a failure of this kind. The one place that says it: no failure keeps an advice of its own. */
public val FailureKind.retry: Retry
    get() =
        when (this) {
            is FailureKind.Offline, is FailureKind.NotSecure -> Retry.WhenNetworkChanges
            is FailureKind.NoConnection, is FailureKind.TooSlow -> Retry.Soon
            is FailureKind.Busy ->
                when (val said = wait) {
                    is Wait.AtLeast -> Retry.After(said.time)
                    Wait.Unstated -> Retry.Soon
                }
            is FailureKind.NeedsUser -> Retry.AfterUser
            is FailureKind.Declined, is FailureKind.PeerBroken, is FailureKind.WrongCall, is FailureKind.Stopped, is FailureKind.Unexpected,
            -> Retry.NotAsIs
        }

/** Whether it passes by itself, so that a client may ask again without anybody doing something: what our own `retry` and reconnect go by. */
@InternalOutcomeApi
public val FailureKind.passes: Boolean
    get() =
        when (this) {
            is FailureKind.Offline, is FailureKind.NoConnection, is FailureKind.TooSlow, is FailureKind.Busy -> true
            is FailureKind.NotSecure, is FailureKind.NeedsUser, is FailureKind.Declined, is FailureKind.PeerBroken,
            is FailureKind.WrongCall, is FailureKind.Stopped, is FailureKind.Unexpected,
            -> false
        }
