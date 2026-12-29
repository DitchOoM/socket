package com.ditchoom.io.datagram

import com.ditchoom.buffer.ByteCount
import com.ditchoom.io.InternalIoApi
import com.ditchoom.outcome.Failure
import com.ditchoom.outcome.Value
import com.ditchoom.sansio.EngineApi

/**
 * Why a datagram engine refused a call, in one vocabulary for every platform: an engine maps its own error once (a
 * native code, a JDK exception type, a negative completion result, a Network.framework error) into one of these, and
 * the code above it matches on the leaf and never on a platform's number or message text.
 *
 * Four families, by who is told and what ends:
 * - [PeerRefusal]: about one peer. Told to machines; nothing ends. Closed at this level (five kinds): `when` over it.
 * - [LinkRefusal]: about the whole socket. Ends the link. Closed at this level (four kinds).
 * - [OpenRefusal]: only when a socket is opened; never reaches a machine. Its leaves may grow: match the ones you handle and use `else`, which the compiler asks for.
 * - [NotNow]: inside one pass only (the socket has no room or nothing to read): a link's caller sees it as a settled outcome, never as a refusal of a call.
 *
 * **Coarse to fine.** [PeerRefusal.Unreachable], [LinkRefusal.Broken] and [NotNow] each have closed parents that say what the refusal means for
 * whoever hears it, and leaves under them that say what happened. A `when` over the parents is complete, and stays so when a leaf is added, in
 * source and in a program compiled before. The leaves may grow, and so may those of [OpenRefusal]: a `when` that lists leaves needs a parent or
 * an `else` behind them, which the compiler asks for.
 *
 * A refusal an engine cannot name keeps what the platform said ([LinkRefusal.Broken.Os], [LinkRefusal.Broken.Platform]), so nothing
 * is lost and nothing is guessed.
 */
@EngineApi
sealed interface DatagramRefusal {
    /**
     * A refusal that is about one peer and not about the socket: the datagram for that peer is consumed with it, and the
     * records for other peers go on (see [RecordOutcome.Refused]).
     */
    sealed interface PeerRefusal : DatagramRefusal {
        /** The datagram is larger than the path takes, or a segmented send was refused by the device. */
        sealed interface TooLarge : PeerRefusal {
            /** The limit is not known where the refusal was made. */
            data object LimitUnknown : TooLarge

            /** The path takes at most [limit] per datagram. */
            @Value
            class Over(
                val limit: ByteCount,
            ) : TooLarge
        }

        /** The datagram did not reach the peer, or will not. Closed at this level (three kinds); their leaves may grow. */
        sealed interface Unreachable : PeerRefusal {
            /** The peer's host is there, and nobody listens at the port. */
            sealed interface NobodyListens : Unreachable

            /** A host at the other side or on the way got the datagram and answered that it does not take it. */
            sealed interface Rejected : Unreachable

            /**
             * There is no way to the peer from here at this moment: by this host's own word, or by a router's. A system uses the same words for
             * both (a neighbour that does not answer, a route that is gone, an ICMP answer), so which of the two it was is not told. It may pass.
             */
            sealed interface NoRoute : Unreachable

            /** The peer answered an ICMP port unreachable (a connected socket, or a platform that tells). */
            data object Port : NobodyListens

            /** No route to the peer's host. */
            data object Host : NoRoute

            /**
             * The interface the datagram was to leave by, or the local address it was to leave from, is gone or has no route to the peer, or the
             * datagram names two interfaces. Other datagrams of the link are not affected.
             */
            data object Interface : NoRoute

            /** No route to the peer's network now, here or from a router on the way. */
            data object Network : NoRoute

            /** The peer's host answered that it does not take UDP (an ICMP protocol unreachable). */
            data object Protocol : Rejected

            /** A host on the way could not read a datagram's header (an ICMP parameter problem). */
            data object HeaderRefused : Rejected
        }

        /** A firewall, a sandbox or a privacy setting does not allow it. */
        data object NotPermitted : PeerRefusal

        /**
         * The system would not send the datagram, for [why], which no kind above names and which says nothing about the peer: an input/output
         * fault, an argument it does not take (port 0 as a target), an error without a leaf.
         */
        @Value
        class SendFailed(
            val why: LinkRefusal.Broken,
        ) : PeerRefusal

        /** No hosted link carries the local end the machine named. Made by a host, never by a link. */
        data object NoSuchEnd : PeerRefusal
    }

    /** About the whole socket: the link ends. */
    sealed interface LinkRefusal :
        PassRefusal,
        DatagramRefusal {
        /** The socket is closed. */
        data object Closed : LinkRefusal

        /** The local network route is gone (also what an open says when no path came). A client on a moving network treats it as the cue to move. */
        data object NetworkGone :
            LinkRefusal,
            OpenRefusal

        /**
         * A layer between the socket and the machine ended for a reason of its own, [why]: a handshake that failed, a path that was not found. It
         * is a failure of that layer's module. Made by a layer ([PassingLayer]), never by a link.
         */
        @Value
        class Layer(
            val why: Failure,
        ) : LinkRefusal

        /**
         * The loop's poller does not watch the socket any more, for [why]: the system was out of memory or of watches, or the descriptor was closed under
         * the loop. Nobody would hear of what arrives, so the link is closed; a new one may be opened. Made by a loop, never by a link.
         */
        @Value
        class NotWatched(
            val why: Failure,
        ) : LinkRefusal

        /** The socket failed, or cannot do what it was asked. Also what a failed open can say. Closed at this level (three kinds); their leaves may grow. */
        sealed interface Broken :
            LinkRefusal,
            OpenRefusal {
            /** The system took the socket from its process: nothing works on it any more, and a new one has to be opened. */
            sealed interface Taken : Broken

            /** What was asked for is not to be had here, however often it is asked. */
            sealed interface NotOffered : Broken

            /** The system failed at it. The same call may work at another time. */
            sealed interface Failed : Broken

            /** A batched call (several datagrams, or segmented) is refused here: the engine steps down to the next one. */
            @Value
            class CallRefused(
                val call: BatchCall,
            ) : NotOffered

            /** The platform does not have the call or the option asked for. */
            data object Unsupported : NotOffered

            /** An argument was refused: a value outside what the socket takes. */
            data object Invalid : NotOffered

            /** The system had no memory for the socket. */
            data object OutOfMemory : Failed

            /** The system took the socket from its process (Android, when a socket's network is gone): it is connected to nobody from then on. */
            data object Aborted : Taken

            /** An input/output fault below the socket. */
            data object Io : Failed

            /** The operating system's own error [errno], which this vocabulary has no leaf for. One without a number is [Unnamed]. */
            @Value
            class Os private constructor(
                val errno: Int,
            ) : Failed {
                @EngineApi
                companion object {
                    /** The error of number [errno], or [Unnamed] for one that is no number of an error (zero, or a negative one). */
                    fun of(errno: Int): Failed = if (errno > 0) Os(errno) else Unnamed
                }
            }

            /** An error that has no leaf here, and the platform gave no number either. */
            data object Unnamed : Failed

            /** An error of a platform's own, non-POSIX [domain] (Network.framework), with its [code]. */
            @Value
            class Platform(
                val domain: PlatformDomain,
                val code: Int,
            ) : Failed
        }
    }

    /** A refusal of a whole pass: [LinkRefusal] (the socket is gone) or [NotNow] (try the pass again). What [SendResult.Refused] and [ReceiveResult.Refused] carry. */
    sealed interface PassRefusal : DatagramRefusal

    /** Only at open. Never reaches a machine. Leaves may grow. */
    sealed interface OpenRefusal : DatagramRefusal

    /** Nothing can be done this pass. Closed at this level, by what ends the wait (two kinds); their leaves may grow. */
    sealed interface NotNow : PassRefusal {
        /** Until the socket is ready: its poller says when. */
        sealed interface UntilReady : NotNow

        /** Until some time has passed: the poller may call the socket ready all along, so a timer ends the wait. */
        sealed interface UntilLater : NotNow

        /** The socket has no room or nothing to read now. */
        data object WouldBlock : UntilReady

        /** The system had no buffer space for the datagram (a full interface queue). Transient. */
        data object NoBuffers : UntilLater

        /**
         * A read failed as [why] says, on a socket that has not said that it is closed. It is a hint like any other: the link is read on, less
         * often while it goes on failing, since its poller may report the same failure at once each time ([ReadPause]).
         */
        @Value
        class ReadFailed(
            val why: LinkRefusal.Broken,
        ) : UntilLater
    }

    /** The address could not be bound or used. */
    sealed interface Address : OpenRefusal {
        /** Another socket holds the address and port. */
        data object InUse : Address

        /** No interface of this host has the address. */
        data object Unavailable : Address

        /** The system does not let this application bind it: a port below 1024 without the privilege, or a sandbox. */
        data object NotPermitted : Address

        /** The platform has no socket of the address's family. */
        data object FamilyUnsupported : Address

        /** The platform opens IPv6 sockets that take IPv4 too and no others (the JDK), and one of IPv6 alone was asked for. */
        data object DualStackOnly : Address
    }

    /** A multicast group could not be joined or left. The link stays open and keeps the groups it has. Leaves may grow. */
    sealed interface Group : OpenRefusal {
        /** The address is not a multicast address of the link's family, or the one source named is not an address of it. */
        data object NotAGroup : Group

        /** The interface named is not there (any more) or has no address to join from, or none was named. */
        data object NoSuchInterface : Group

        /** The link is a member already, on that interface. */
        data object AlreadyJoined : Group

        /** The link is not a member, so there is nothing to leave. */
        data object NotJoined : Group

        /** The system lets this socket join no further group. */
        data object TooMany : Group

        /** The engine joins groups from any sender only: a JDK without source-specific multicast. */
        data object SourceNotSupported : Group

        /** The operating system's own error [errno], which this vocabulary has no leaf for. One without a number is [Unnamed]. */
        @Value
        class Os private constructor(
            val errno: Int,
        ) : Group {
            @EngineApi
            companion object {
                /** The error of number [errno], or [Unnamed] for one that is no number of an error (zero, or a negative one). */
                fun of(errno: Int): Group = if (errno > 0) Os(errno) else Unnamed
            }
        }

        /** An error that has no leaf here, and the platform gave no number either. */
        data object Unnamed : Group

        /** The system does not let this application join: on iOS and tvOS without the multicast entitlement or the user's local network permission. */
        data object NotPermitted : Group
    }

    /** The socket was asked to ride one network, and it could not. */
    sealed interface Pin : OpenRefusal {
        /** This platform pins no socket to a network, or not to this kind of binding. */
        data object Unpinnable : Pin

        /** The network to ride is gone, or has no way to the peer. */
        data object NetworkGone : Pin

        /** The network is not this application's to use. */
        data object NotPermitted : Pin

        /** The platform refused the pin for a reason with no leaf here; [cause] is what it said. */
        @Value
        class Refused(
            val cause: LinkRefusal.Broken,
        ) : Pin
    }

    /**
     * The JNI binding of a JDK before 21 reads a direct buffer's address through `java.nio`, which the JVM keeps closed until it
     * is told otherwise: add [flag] to the JVM arguments. QUIC refuses with the same flag text.
     */
    @Value
    class NativeAccessClosed(
        val flag: String,
    ) : OpenRefusal

    /** No descriptor was left to open the socket. */
    sealed interface Descriptors : OpenRefusal {
        /** This process is at its open-file limit. */
        data object Process : Descriptors

        /** The system is. */
        data object System : Descriptors
    }

    /** The kernel has no io_uring, or a sandbox forbids it. */
    data object IoUringUnavailable : OpenRefusal
}

/** What a platform that gave [reason] for not pinning a socket to its network said, by the kinds of [DatagramRefusal.Pin]. */
@InternalIoApi
fun pinRefusalOf(reason: DatagramRefusal): DatagramRefusal.Pin =
    when (reason) {
        is DatagramRefusal.Pin -> reason
        DatagramRefusal.LinkRefusal.NetworkGone, is DatagramRefusal.PeerRefusal.Unreachable.NoRoute, is DatagramRefusal.Address ->
            DatagramRefusal.Pin.NetworkGone
        DatagramRefusal.PeerRefusal.NotPermitted -> DatagramRefusal.Pin.NotPermitted
        is DatagramRefusal.LinkRefusal.Broken -> DatagramRefusal.Pin.Refused(reason)
        is DatagramRefusal.PeerRefusal, is DatagramRefusal.LinkRefusal, is DatagramRefusal.NotNow, is DatagramRefusal.OpenRefusal ->
            DatagramRefusal.Pin.Refused(DatagramRefusal.LinkRefusal.Broken.Unnamed)
    }

/**
 * Nobody, ever: there is no such refusal. It stands under every parent whose leaves may grow, where only this file sees it, so that a `when`
 * which lists the leaves is not complete anywhere else and has to name the parent (or an `else`) as well. A leaf added later then breaks
 * neither its compile nor a program that was compiled before.
 */
private class MayGrow private constructor() :
    DatagramRefusal.PeerRefusal.Unreachable.NobodyListens,
    DatagramRefusal.PeerRefusal.Unreachable.Rejected,
    DatagramRefusal.PeerRefusal.Unreachable.NoRoute,
    DatagramRefusal.LinkRefusal.Broken.Taken,
    DatagramRefusal.LinkRefusal.Broken.NotOffered,
    DatagramRefusal.LinkRefusal.Broken.Failed,
    DatagramRefusal.NotNow.UntilReady,
    DatagramRefusal.NotNow.UntilLater,
    DatagramRefusal.Address,
    DatagramRefusal.Group,
    DatagramRefusal.Pin,
    DatagramRefusal.Descriptors

/** As [MayGrow], for a kind of open refusal beside the ones there are. */
private class MayGrowAtOpen private constructor() : DatagramRefusal.OpenRefusal

/** The batched calls a link steps down from when a kernel refuses one. */
@EngineApi
enum class BatchCall {
    SendSeveral,
    SendSegmented,
    ReceiveSeveral,
    ReceiveCoalesced,
}

/** A platform's own error space, other than POSIX errno. */
@EngineApi
enum class PlatformDomain {
    NetworkFramework,
    Dns,
    Tls,
}

/** A refusal as a word: its leaf, and the platform's number where it has no leaf. Never the platform's message text. */
internal fun DatagramRefusal.shown(): String =
    when (this) {
        is MayGrow, is MayGrowAtOpen -> "MayGrow"
        DatagramRefusal.NotNow.WouldBlock -> "WouldBlock"
        is DatagramRefusal.PeerRefusal.TooLarge.Over -> "TooLarge(${limit.inWholeBytes} B)"
        DatagramRefusal.PeerRefusal.TooLarge.LimitUnknown -> "TooLarge"
        DatagramRefusal.LinkRefusal.NetworkGone -> "NoRoute.Network"
        DatagramRefusal.PeerRefusal.Unreachable.Host -> "NoRoute.Host"
        DatagramRefusal.PeerRefusal.Unreachable.Port -> "PortUnreachable"
        DatagramRefusal.PeerRefusal.Unreachable.Interface -> "NoRoute.Interface"
        DatagramRefusal.PeerRefusal.Unreachable.Network -> "NoRoute.PeerNetwork"
        DatagramRefusal.PeerRefusal.Unreachable.Protocol -> "ProtocolUnreachable"
        DatagramRefusal.PeerRefusal.Unreachable.HeaderRefused -> "HeaderRefused"
        DatagramRefusal.NotNow.NoBuffers -> "NoBuffers"
        is DatagramRefusal.NotNow.ReadFailed -> "ReadFailed(${why.shown()})"
        DatagramRefusal.PeerRefusal.NotPermitted -> "NotPermitted"
        DatagramRefusal.PeerRefusal.NoSuchEnd -> "NoSuchEnd"
        is DatagramRefusal.PeerRefusal.SendFailed -> "SendFailed(${why.shown()})"
        DatagramRefusal.LinkRefusal.Closed -> "Closed"
        is DatagramRefusal.LinkRefusal.Layer -> "Layer($why)"
        is DatagramRefusal.LinkRefusal.NotWatched -> "NotWatched($why)"
        DatagramRefusal.Address.InUse -> "Address.InUse"
        DatagramRefusal.Address.Unavailable -> "Address.Unavailable"
        DatagramRefusal.Address.FamilyUnsupported -> "Address.FamilyUnsupported"
        DatagramRefusal.Address.DualStackOnly -> "Address.DualStackOnly"
        DatagramRefusal.Address.NotPermitted -> "Address.NotPermitted"
        DatagramRefusal.Group.NotAGroup -> "Group.NotAGroup"
        DatagramRefusal.Group.NoSuchInterface -> "Group.NoSuchInterface"
        DatagramRefusal.Group.AlreadyJoined -> "Group.AlreadyJoined"
        DatagramRefusal.Group.NotJoined -> "Group.NotJoined"
        DatagramRefusal.Group.TooMany -> "Group.TooMany"
        DatagramRefusal.Group.SourceNotSupported -> "Group.SourceNotSupported"
        is DatagramRefusal.Group.Os -> "Group.Os($errno)"
        DatagramRefusal.Group.Unnamed -> "Group.Unnamed"
        DatagramRefusal.Group.NotPermitted -> "Group.NotPermitted"
        DatagramRefusal.Pin.Unpinnable -> "Pin.Unpinnable"
        DatagramRefusal.Pin.NetworkGone -> "Pin.NetworkGone"
        DatagramRefusal.Pin.NotPermitted -> "Pin.NotPermitted"
        is DatagramRefusal.Pin.Refused -> "Pin.Refused(${cause.shown()})"
        DatagramRefusal.Descriptors.Process -> "Descriptors.Process"
        DatagramRefusal.Descriptors.System -> "Descriptors.System"
        is DatagramRefusal.LinkRefusal.Broken.CallRefused -> "CallRefused($call)"
        is DatagramRefusal.NativeAccessClosed -> "NativeAccessClosed($flag)"
        DatagramRefusal.LinkRefusal.Broken.Unsupported -> "Unsupported"
        DatagramRefusal.LinkRefusal.Broken.Invalid -> "Invalid"
        DatagramRefusal.LinkRefusal.Broken.OutOfMemory -> "OutOfMemory"
        DatagramRefusal.LinkRefusal.Broken.Aborted -> "Aborted"
        DatagramRefusal.LinkRefusal.Broken.Io -> "Io"
        DatagramRefusal.IoUringUnavailable -> "IoUringUnavailable"
        is DatagramRefusal.LinkRefusal.Broken.Os -> "Os($errno)"
        DatagramRefusal.LinkRefusal.Broken.Unnamed -> "Unnamed"
        is DatagramRefusal.LinkRefusal.Broken.Platform -> "Platform($domain, $code)"
    }
