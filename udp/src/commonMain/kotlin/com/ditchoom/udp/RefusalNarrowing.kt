package com.ditchoom.udp

import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.LinkFailures
import com.ditchoom.io.datagram.DatagramRefusal
import com.ditchoom.io.datagram.PeerKey
import com.ditchoom.io.datagram.ReceiveResult
import com.ditchoom.outcome.End
import com.ditchoom.outcome.LossCause
import com.ditchoom.outcome.LossKind
import com.ditchoom.transport.IoFault
import com.ditchoom.transport.PlatformCode
import com.ditchoom.transport.SocketOperation

// An engine's error mapper answers in the whole vocabulary: one code, one leaf. The place that uses the answer knows which family it
// can carry (a read, a record, a pass, a close, an open), and these say what the leaves of the other families mean there. A leaf the place
// cannot carry is reported as the platform's own unnamed error, so nothing is guessed.
//
// The rule for a socket in use: word of one datagram, or of the path as it is at this moment, never ends a link. UDP promises no delivery,
// and the protocol above has its own timeouts. A system hands an ICMP answer to the next call of the socket, whichever that is, so what a
// call answers may be about an earlier datagram. An error nobody has a name for is a hint as well, however often it comes. A link ends when
// its socket says that it is closed or that the system took it, and when the platform has no such call. No `when` here has an `else`: each
// names the parents the vocabulary closes, and before them the leaves that mean something of their own here. So a new parent does not compile
// until it is said what it means, and a new leaf means what its parent does.

/** What a system's answer to a read says. */
@OptIn(InternalIoApi::class)
internal sealed interface ReadSays {
    /** Word of an earlier datagram or of the path: the socket reads on. */
    class Notice(
        val why: DatagramRefusal.PeerRefusal,
    ) : ReadSays

    /** Nothing can be read at this moment, or the read failed without a word that the socket is gone: read again later ([com.ditchoom.io.datagram.ReadPause]). */
    class NotNow(
        val refusal: DatagramRefusal.NotNow,
    ) : ReadSays

    /** The socket itself is refused: its end. */
    class Ends(
        val refusal: DatagramRefusal.LinkRefusal,
    ) : ReadSays
}

/** This answer to a read. */
@OptIn(InternalIoApi::class)
internal fun DatagramRefusal.onARead(): ReadSays =
    when (this) {
        is DatagramRefusal.PeerRefusal -> ReadSays.Notice(this)
        DatagramRefusal.LinkRefusal.NetworkGone -> ReadSays.Notice(DatagramRefusal.PeerRefusal.Unreachable.Network)
        is DatagramRefusal.Address -> ReadSays.Notice(DatagramRefusal.PeerRefusal.Unreachable.Interface)
        is DatagramRefusal.NotNow -> ReadSays.NotNow(this)
        DatagramRefusal.LinkRefusal.Broken.OutOfMemory -> ReadSays.NotNow(DatagramRefusal.NotNow.NoBuffers)
        DatagramRefusal.LinkRefusal.Closed,
        is DatagramRefusal.LinkRefusal.Layer,
        is DatagramRefusal.LinkRefusal.NotWatched,
        is DatagramRefusal.LinkRefusal.Broken.Taken,
        DatagramRefusal.LinkRefusal.Broken.Unsupported,
        -> ReadSays.Ends(this as DatagramRefusal.LinkRefusal)
        is DatagramRefusal.LinkRefusal.Broken -> ReadSays.NotNow(DatagramRefusal.NotNow.ReadFailed(this))
        is DatagramRefusal.OpenRefusal ->
            ReadSays.NotNow(DatagramRefusal.NotNow.ReadFailed(DatagramRefusal.LinkRefusal.Broken.Unnamed))
    }

/** How a channel ends that this answer ended: the system took its socket, or a layer or the socket itself failed, by the platform's own [code]. */
@OptIn(InternalIoApi::class)
internal fun ReadSays.Ends.end(code: PlatformCode): End =
    when (val refusal = refusal) {
        is DatagramRefusal.LinkRefusal.Broken.Taken -> LinkFailures.takenByOs
        is DatagramRefusal.LinkRefusal.Layer -> End.Lost(LossKind.Other, LossCause.Failed(refusal.why))
        is DatagramRefusal.LinkRefusal.NotWatched -> End.Lost(LossKind.Other, LossCause.Failed(refusal.why))
        DatagramRefusal.LinkRefusal.NetworkGone -> LinkFailures.networkGone
        // The descriptor was no socket of ours, or the platform has no such call: neither is the network's doing.
        DatagramRefusal.LinkRefusal.Closed, is DatagramRefusal.LinkRefusal.Broken ->
            End.Lost(LossKind.Other, LossCause.Failed(IoFault.CallRejected(SocketOperation.Read, code)))
    }

/** This answer to a link's read, on a socket connected to [peer]; a socket of any peer cannot say whose a notice is ([PeerKey.Unknown]), and reads nothing. */
@OptIn(InternalIoApi::class)
internal fun DatagramRefusal.asReceiveResult(peer: PeerKey): ReceiveResult =
    when (val says = onARead()) {
        is ReadSays.Notice -> if (peer == PeerKey.Unknown) ReceiveResult.Empty else ReceiveResult.PeerRefused(peer, says.why)
        is ReadSays.NotNow -> ReceiveResult.Refused(says.refusal)
        is ReadSays.Ends -> ReceiveResult.Refused(says.refusal)
    }

/**
 * This answer to one record's send on a link connected to one peer: what is about the peer or the path is the record's refusal, and the
 * link goes on. A local address the system no longer has (Linux: an invalid argument) is the path's too, since the address may come back.
 * A shortage of memory passes, as a full queue does, and what no leaf names is that datagram's. What is left is the socket's.
 */
@OptIn(InternalIoApi::class)
internal fun DatagramRefusal.forRecordOfOnePeer(): DatagramRefusal =
    when (this) {
        is DatagramRefusal.PeerRefusal, is DatagramRefusal.NotNow -> this
        DatagramRefusal.LinkRefusal.NetworkGone -> DatagramRefusal.PeerRefusal.Unreachable.Network
        is DatagramRefusal.Address, DatagramRefusal.LinkRefusal.Broken.Invalid -> DatagramRefusal.PeerRefusal.Unreachable.Interface
        DatagramRefusal.LinkRefusal.Broken.OutOfMemory -> DatagramRefusal.NotNow.NoBuffers
        DatagramRefusal.LinkRefusal.Closed,
        is DatagramRefusal.LinkRefusal.Layer,
        is DatagramRefusal.LinkRefusal.NotWatched,
        is DatagramRefusal.LinkRefusal.Broken.Taken,
        DatagramRefusal.LinkRefusal.Broken.Unsupported,
        -> this
        is DatagramRefusal.LinkRefusal.Broken -> DatagramRefusal.PeerRefusal.SendFailed(this)
        is DatagramRefusal.OpenRefusal -> DatagramRefusal.PeerRefusal.SendFailed(DatagramRefusal.LinkRefusal.Broken.Unnamed)
    }

/** This answer as the refusal of a whole pass: an address that is gone under a socket is the network gone; a leaf that is about one peer or only about open has no meaning for a pass. */
@OptIn(InternalIoApi::class)
internal fun DatagramRefusal.forPass(): DatagramRefusal.PassRefusal =
    when (this) {
        is DatagramRefusal.PassRefusal -> this
        is DatagramRefusal.Address -> DatagramRefusal.LinkRefusal.NetworkGone
        is DatagramRefusal.PeerRefusal, is DatagramRefusal.OpenRefusal -> DatagramRefusal.LinkRefusal.Broken.Unnamed
    }

/**
 * This answer to one record's send on a link of any peer. The target is the datagram's, so what the system says about it is that record's
 * refusal: no route is [DatagramRefusal.PeerRefusal.Unreachable.Network], no address to leave from
 * [DatagramRefusal.PeerRefusal.Unreachable.Interface], and what says nothing about the peer (an input/output fault, an argument the system
 * does not take, an error no leaf names) [DatagramRefusal.PeerRefusal.SendFailed] with its reason. The link goes on. A shortage of memory
 * passes, as a full queue does. What is left ends the link: the socket is closed, or the platform has no such call. A socket that is broken
 * in any other way says so to its next read.
 */
@OptIn(InternalIoApi::class)
internal fun DatagramRefusal.forRecordOfAnyPeer(): DatagramRefusal =
    when (this) {
        is DatagramRefusal.PeerRefusal, is DatagramRefusal.NotNow -> this
        DatagramRefusal.LinkRefusal.Closed,
        is DatagramRefusal.LinkRefusal.Layer,
        is DatagramRefusal.LinkRefusal.NotWatched,
        is DatagramRefusal.LinkRefusal.Broken.Taken,
        DatagramRefusal.LinkRefusal.Broken.Unsupported,
        -> this
        DatagramRefusal.LinkRefusal.NetworkGone -> DatagramRefusal.PeerRefusal.Unreachable.Network
        is DatagramRefusal.Address -> DatagramRefusal.PeerRefusal.Unreachable.Interface
        DatagramRefusal.LinkRefusal.Broken.OutOfMemory -> DatagramRefusal.NotNow.NoBuffers
        is DatagramRefusal.LinkRefusal.Broken.NotOffered, is DatagramRefusal.LinkRefusal.Broken.Failed ->
            DatagramRefusal.PeerRefusal.SendFailed(this)
        is DatagramRefusal.OpenRefusal -> DatagramRefusal.PeerRefusal.SendFailed(DatagramRefusal.LinkRefusal.Broken.Unnamed)
    }

/** This answer as the refusal of a close: only a socket's own refusals make sense. */
@OptIn(InternalIoApi::class)
internal fun DatagramRefusal.forClose(): DatagramRefusal.LinkRefusal =
    when (this) {
        is DatagramRefusal.LinkRefusal -> this
        is DatagramRefusal.PeerRefusal,
        is DatagramRefusal.NotNow,
        is DatagramRefusal.OpenRefusal,
        -> DatagramRefusal.LinkRefusal.Broken.Unnamed
    }

/** This answer as the refusal of an open (or of a re-open): a leaf that only a running socket can say is the platform's own unnamed error. */
@OptIn(InternalIoApi::class)
internal fun DatagramRefusal.forOpen(): DatagramRefusal.OpenRefusal =
    when (this) {
        is DatagramRefusal.OpenRefusal -> this
        // While a socket is opened there is no peer to refuse: what is not permitted is the bind.
        DatagramRefusal.PeerRefusal.NotPermitted -> DatagramRefusal.Address.NotPermitted
        // Nor a host that could answer about its protocols: what is not available is an option of the socket.
        DatagramRefusal.PeerRefusal.Unreachable.Protocol -> DatagramRefusal.LinkRefusal.Broken.Unsupported
        // A connected socket looks for its route when it is opened, and there is none.
        is DatagramRefusal.PeerRefusal.Unreachable.NoRoute -> DatagramRefusal.LinkRefusal.NetworkGone
        is DatagramRefusal.PeerRefusal.SendFailed -> why
        DatagramRefusal.LinkRefusal.Closed,
        is DatagramRefusal.LinkRefusal.Layer,
        is DatagramRefusal.LinkRefusal.NotWatched,
        is DatagramRefusal.PeerRefusal.Unreachable.NobodyListens,
        is DatagramRefusal.PeerRefusal.Unreachable.Rejected,
        is DatagramRefusal.PeerRefusal.TooLarge,
        DatagramRefusal.PeerRefusal.NoSuchEnd,
        is DatagramRefusal.NotNow,
        -> DatagramRefusal.LinkRefusal.Broken.Unnamed
    }
