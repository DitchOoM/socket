package com.ditchoom.io.datagram

import com.ditchoom.buffer.ByteCount
import com.ditchoom.io.InternalIoApi
import com.ditchoom.outcome.Value

/**
 * Why a datagram engine refused a call, in one vocabulary for every platform: an engine maps its own error once (a
 * native code, a JDK exception type, a negative completion result, a Network.framework error) into one of these, and
 * the code above it matches on the leaf and never on a platform's number or message text.
 *
 * A refusal an engine cannot name keeps what the platform said ([Os], [Platform]), so nothing is lost and nothing is
 * guessed.
 */
@InternalIoApi
sealed interface DatagramRefusal {
    /**
     * A refusal that is about one peer and not about the socket: the datagram for that peer is consumed with it, and the
     * records for other peers go on (see [RecordOutcome.Refused]).
     */
    sealed interface PerPeer : DatagramRefusal

    /** The socket has no room or nothing to read now. Internal to a pass: it never reaches a suspending verb. */
    data object WouldBlock : DatagramRefusal

    /** The datagram is larger than the path takes, or a segmented send was refused by the device. */
    sealed interface TooLarge :
        DatagramRefusal,
        PerPeer {
        /** The limit is not known where the refusal was made. */
        data object LimitUnknown : TooLarge

        /** The path takes at most [limit] per datagram. */
        @Value
        class Over(
            val limit: ByteCount,
        ) : TooLarge
    }

    /** The local route is gone. A client on a moving network treats it as the cue to move. */
    sealed interface NoRoute : DatagramRefusal {
        data object Network : NoRoute

        data object Host : NoRoute, PerPeer
    }

    /** The peer answered an ICMP port unreachable, on a connected socket. */
    data object PortUnreachable : DatagramRefusal, PerPeer

    /** The system had no buffer space for the datagram. Transient. */
    data object NoBuffers : DatagramRefusal

    /** A firewall, a sandbox or a privacy setting does not allow it. */
    data object NotPermitted : DatagramRefusal, PerPeer

    /** The socket is closed. */
    data object Closed : DatagramRefusal

    /** The address could not be bound or used. */
    sealed interface Address : DatagramRefusal {
        /** Another socket holds the address and port. */
        data object InUse : Address

        /** No interface of this host has the address. */
        data object Unavailable : Address

        /** The platform has no socket of the address's family. */
        data object FamilyUnsupported : Address
    }

    /** The socket was asked to ride one network, and it could not. */
    sealed interface Pin : DatagramRefusal {
        /** This platform pins no socket to a network, or not to this kind of binding. */
        data object Unpinnable : Pin

        /** The platform refused the pin (the network is gone, or is not this app's); [cause] is what it said. */
        @Value
        class Refused(
            val cause: DatagramRefusal,
        ) : Pin
    }

    /** No descriptor was left to open the socket. */
    sealed interface Descriptors : DatagramRefusal {
        /** This process is at its open-file limit. */
        data object Process : Descriptors

        /** The system is. */
        data object System : Descriptors
    }

    /** A batched call (several datagrams, or segmented) is refused here: the engine steps down to the next one. */
    class CallRefused(
        val call: BatchCall,
    ) : DatagramRefusal

    /**
     * The JNI binding of a JDK before 21 reads a direct buffer's address through `java.nio`, which the JVM keeps closed until it
     * is told otherwise: add [flag] to the JVM arguments. QUIC refuses with the same flag text.
     */
    @Value
    class NativeAccessClosed(
        val flag: String,
    ) : DatagramRefusal

    /** The platform does not have the call or the option asked for. */
    data object Unsupported : DatagramRefusal

    /** An argument was refused: a value outside what the socket takes. */
    data object Invalid : DatagramRefusal

    /** The system had no memory for the socket. */
    data object OutOfMemory : DatagramRefusal

    /** An input/output fault below the socket. */
    data object Io : DatagramRefusal

    /** The kernel has no io_uring, or a sandbox forbids it. */
    data object IoUringUnavailable : DatagramRefusal

    /** The operating system's own error [errno], which this vocabulary has no leaf for; `-1` where the platform gave no number. */
    class Os(
        val errno: Int,
    ) : DatagramRefusal

    /** An error of a platform's own, non-POSIX [domain] (Network.framework), with its [code]. */
    class Platform(
        val domain: PlatformDomain,
        val code: Int,
    ) : DatagramRefusal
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
