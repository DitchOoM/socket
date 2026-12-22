package com.ditchoom.io.datagram

import com.ditchoom.buffer.ByteCount
import com.ditchoom.io.InternalIoApi
import com.ditchoom.outcome.Value

/**
 * Why a datagram engine refused a call, in one vocabulary for every platform: an engine maps its own error once (a
 * native code, a JDK exception type, a negative completion result, a Network.framework error) into one of these, and
 * the code above it matches on the leaf and never on a platform's number or message text.
 *
 * Four families, by who is told and what ends:
 * - [PeerRefusal]: about one peer. Told to machines; nothing ends. Closed at this level (four kinds): `when` over it.
 * - [LinkRefusal]: about the whole socket. Ends the link. Closed at this level (three kinds).
 * - [OpenRefusal]: only when a socket is opened; never reaches a machine. Its leaves may grow: match the ones you handle and use `else`.
 * - [NotNow]: inside one pass only (the socket has no room or nothing to read): a link's caller sees it as a settled outcome, never as a refusal of a call.
 *
 * Leaves under [PeerRefusal.Unreachable], [LinkRefusal.Broken] and [OpenRefusal] may grow; match them with `else`.
 * A refusal an engine cannot name keeps what the platform said ([LinkRefusal.Broken.Os], [LinkRefusal.Broken.Platform]), so nothing
 * is lost and nothing is guessed.
 */
@InternalIoApi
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

        /** The network answered that the peer cannot be reached. Leaves may grow. */
        sealed interface Unreachable : PeerRefusal {
            /** The peer answered an ICMP port unreachable (a connected socket, or a platform that tells). */
            data object Port : Unreachable

            /** No route to the peer's host. */
            data object Host : Unreachable

            /**
             * The interface the datagram was to leave by, or the local address it was to leave from, is gone or has no route to the peer, or the
             * datagram names two interfaces. Other datagrams of the link are not affected.
             */
            data object Interface : Unreachable
        }

        /** A firewall, a sandbox or a privacy setting does not allow it. */
        data object NotPermitted : PeerRefusal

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

        /** The socket failed for a reason this vocabulary has a leaf for. Leaves may grow. Also what a failed open can say. */
        sealed interface Broken :
            LinkRefusal,
            OpenRefusal {
            /** A batched call (several datagrams, or segmented) is refused here: the engine steps down to the next one. */
            @Value
            class CallRefused(
                val call: BatchCall,
            ) : Broken

            /** The platform does not have the call or the option asked for. */
            data object Unsupported : Broken

            /** An argument was refused: a value outside what the socket takes. */
            data object Invalid : Broken

            /** The system had no memory for the socket. */
            data object OutOfMemory : Broken

            /** An input/output fault below the socket. */
            data object Io : Broken

            /** The operating system's own error [errno], which this vocabulary has no leaf for; `-1` where the platform gave no number. */
            @Value
            class Os(
                val errno: Int,
            ) : Broken

            /** An error of a platform's own, non-POSIX [domain] (Network.framework), with its [code]. */
            @Value
            class Platform(
                val domain: PlatformDomain,
                val code: Int,
            ) : Broken
        }
    }

    /** A refusal of a whole pass: [LinkRefusal] (the socket is gone) or [NotNow] (try the pass again). What [SendResult.Refused] and [ReceiveResult.Refused] carry. */
    sealed interface PassRefusal : DatagramRefusal

    /** Only at open. Never reaches a machine. Leaves may grow. */
    sealed interface OpenRefusal : DatagramRefusal

    /** Nothing can be done this pass. Closed: two kinds. */
    sealed interface NotNow : PassRefusal {
        /** The socket has no room or nothing to read now. */
        data object WouldBlock : NotNow

        /** The system had no buffer space for the datagram (a full interface queue). Transient. */
        data object NoBuffers : NotNow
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

        /** The operating system's own error [errno], which this vocabulary has no leaf for; `-1` where the platform gave no number. */
        @Value
        class Os(
            val errno: Int,
        ) : Group

        /** The system does not let this application join: on iOS and tvOS without the multicast entitlement or the user's local network permission. */
        data object NotPermitted : Group
    }

    /** The socket was asked to ride one network, and it could not. */
    sealed interface Pin : OpenRefusal {
        /** This platform pins no socket to a network, or not to this kind of binding. */
        data object Unpinnable : Pin

        /** The platform refused the pin (the network is gone, or is not this app's); [cause] is what it said. */
        @Value
        class Refused(
            val cause: DatagramRefusal,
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

/** The batched calls a link steps down from when a kernel refuses one. */
@InternalIoApi
enum class BatchCall {
    SendSeveral,
    SendSegmented,
    ReceiveSeveral,
    ReceiveCoalesced,
}

/** A platform's own error space, other than POSIX errno. */
@InternalIoApi
enum class PlatformDomain {
    NetworkFramework,
    Dns,
    Tls,
}
