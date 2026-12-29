package com.ditchoom.quic.quiche.core.udp

import com.ditchoom.io.datagram.DatagramRefusal
import com.ditchoom.io.loop.Published
import com.ditchoom.outcome.Failure
import com.ditchoom.outcome.FailureKind
import com.ditchoom.outcome.ProtocolAuthor
import com.ditchoom.quic.quiche.link.LinkRefused

/** What a refused send means for the sender. */
internal sealed interface SendFault {
    /** The socket is full: wait until it is writable. */
    data object Full : SendFault

    /** Another socket took this one's place while the send was under way: send again. */
    data object Replaced : SendFault

    /**
     * One datagram; the socket is fine. [whose] says which: the one handed over, or one sent before it. One preallocated instance per named
     * [DatagramFault]; an unnamed one is made.
     */
    class Datagram(
        val why: DatagramFault,
        val refusal: SendRefusal,
        val whose: Whose = Whose.ThisOne,
    ) : SendFault

    /** The socket is gone. */
    class Socket(
        val fault: SocketFault,
    ) : SendFault
}

/** Which datagram a refusal is about. */
internal enum class Whose {
    /** The one that was handed over: it cannot leave. */
    ThisOne,

    /** One sent before, which a host answered: the system says so at the next send, and does not send what that one was handed. */
    AnEarlierOne,
}

/**
 * Whether this refusal is an answer to a datagram sent before ([Whose.AnEarlierOne]): only a host that got one says that nobody listens, or
 * that it does not take it. No route may be this host's own word about the datagram at hand, so it is not one.
 */
internal fun DatagramRefusal.answersAnEarlierOne(): Boolean =
    this is DatagramRefusal.PeerRefusal.Unreachable.NobodyListens || this is DatagramRefusal.PeerRefusal.Unreachable.Rejected

/** Why the network refused a datagram. */
internal sealed interface SendRefusal {
    data object TooLarge : SendRefusal

    data object NetworkUnreachable : SendRefusal

    data object HostUnreachable : SendRefusal

    data object PortUnreachable : SendRefusal

    data object NoBufferSpace : SendRefusal

    data object PermissionDenied : SendRefusal

    /** An error the mapping does not name, with the platform's own exception. */
    class Unnamed(
        val thrown: Thrown,
    ) : SendRefusal
}

internal enum class DatagramFault {
    TooLarge,
    NetworkUnreachable,
    HostUnreachable,
    PortUnreachable,
    NoBufferSpace,
    PermissionDenied,
    Unnamed,
}

/** Why a socket can no longer be used. */
internal sealed interface SocketFault {
    data object Closed : SocketFault

    /** An error the mapping does not name, and the socket reports closed. */
    class Unnamed(
        val thrown: Thrown,
    ) : SocketFault

    /** The network changed and no socket could be opened again on the same local address and port. */
    class ReopenRefused(
        val thrown: Thrown,
    ) : SocketFault

    /** The local address changed and no socket could be opened at the new one. */
    class MoveRefused(
        val thrown: Thrown,
    ) : SocketFault
}

/** What the I/O implementation answers when asked whether its socket still works (`isOpen`, `SO_ERROR`). */
internal enum class SocketProbe { Open, Closed }

/** A channel a caller lent ended with what its receive or its send threw. */
@OptIn(ProtocolAuthor::class)
internal class LentThrew(
    val thrown: Thrown,
) : Failure {
    override val kind: FailureKind get() = FailureKind.unexpected

    override fun toString(): String = "LentThrew"
}

/**
 * The one classifier of send and receive errors: per datagram, or the socket's end. An error is a hint, however often it comes: a socket
 * ends only when it says itself that it is closed, and what is lost meanwhile is for the connection's own timers to judge. An unnamed
 * error on a socket that still reports open is that datagram's; a read that keeps failing is asked less often
 * ([com.ditchoom.quic.quiche.core.loop.ReceiveRest]).
 */
@Published
internal class SocketErrors(
    /** Whether the socket still works: asked of an unnamed error only. */
    private val probe: () -> SocketProbe,
) {
    private val tooLarge = SendFault.Datagram(DatagramFault.TooLarge, SendRefusal.TooLarge)
    private val networkUnreachable = SendFault.Datagram(DatagramFault.NetworkUnreachable, SendRefusal.NetworkUnreachable)
    private val hostUnreachable = SendFault.Datagram(DatagramFault.HostUnreachable, SendRefusal.HostUnreachable)
    private val portUnreachable = SendFault.Datagram(DatagramFault.PortUnreachable, SendRefusal.PortUnreachable, Whose.AnEarlierOne)
    private val rejected = SendFault.Datagram(DatagramFault.HostUnreachable, SendRefusal.HostUnreachable, Whose.AnEarlierOne)
    private val noBufferSpace = SendFault.Datagram(DatagramFault.NoBufferSpace, SendRefusal.NoBufferSpace)
    private val permissionDenied = SendFault.Datagram(DatagramFault.PermissionDenied, SendRefusal.PermissionDenied)
    private val closed = SendFault.Socket(SocketFault.Closed)

    /**
     * What [refusal] means here. By the vocabulary's parents, so a leaf it gains later means what its parent does; of the ways that are
     * missing, "no route to the host" keeps the name QUIC has for it.
     */
    fun classify(refusal: DatagramRefusal): SendFault =
        when (refusal) {
            is DatagramRefusal.NotNow.UntilReady -> SendFault.Full
            is DatagramRefusal.PeerRefusal.TooLarge -> tooLarge
            is DatagramRefusal.PeerRefusal.Unreachable.NobodyListens -> portUnreachable
            is DatagramRefusal.PeerRefusal.Unreachable.Rejected -> rejected
            is DatagramRefusal.PeerRefusal.Unreachable.Host -> hostUnreachable
            is DatagramRefusal.PeerRefusal.Unreachable.NoRoute, is DatagramRefusal.LinkRefusal.NetworkGone -> networkUnreachable
            is DatagramRefusal.PeerRefusal.NotPermitted -> permissionDenied
            is DatagramRefusal.NotNow.NoBuffers -> noBufferSpace
            // A socket the system took back does not come back: it is the socket's end, as a closed one is. A client that moves on its own is
            // given another socket and lives on; any other connection ends with it (OnSocketLoss).
            is DatagramRefusal.LinkRefusal.Closed,
            is DatagramRefusal.LinkRefusal.NotWatched,
            is DatagramRefusal.LinkRefusal.Broken.Taken,
            -> closed
            is DatagramRefusal.LinkRefusal.Layer -> unnamed(thrownOf(refusal))
            is DatagramRefusal.NotNow.UntilLater,
            is DatagramRefusal.PeerRefusal.NoSuchEnd,
            is DatagramRefusal.PeerRefusal.SendFailed,
            is DatagramRefusal.OpenRefusal,
            -> unnamed(Thrown(LinkRefused(refusal)))
        }

    private fun thrownOf(refusal: DatagramRefusal.LinkRefusal.Layer): Thrown =
        when (val why = refusal.why) {
            is LentThrew -> why.thrown
            else -> Thrown(LinkRefused(refusal))
        }

    private fun unnamed(thrown: Thrown): SendFault =
        when (probe()) {
            SocketProbe.Closed -> SendFault.Socket(SocketFault.Unnamed(thrown))
            SocketProbe.Open -> SendFault.Datagram(DatagramFault.Unnamed, SendRefusal.Unnamed(thrown))
        }
}
