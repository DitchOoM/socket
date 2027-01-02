package com.ditchoom.quic.quiche.core.udp

import com.ditchoom.io.datagram.DatagramRefusal
import com.ditchoom.io.datagram.PeerKey
import com.ditchoom.io.datagram.ReceiveResult

/** Whether the socket a promotion leaves is still written: only where its path stays open beside the one that carries. */
internal enum class LeftWrites { Never, BestEffort }

/** What a promotion leaves behind. */
internal sealed interface LeftSocket {
    /** The path was left for good: its socket is only read. */
    data object ReadOnly : LeftSocket

    /** The path stays open: its socket, bound to [at], is read and written. */
    class Open(
        val at: PeerKey,
    ) : LeftSocket
}

/**
 * The links of one endpoint, owned by one loop, each one socket named by its [SocketTicket] from its opening to its close. One of them
 * carries the connection; the others are read, and are written only while their path is probed. Never blocks.
 *
 * What it adds to a [com.ditchoom.io.datagram.DatagramLink] is only that there may be several: which one a datagram leaves from
 * ([SendBatch.socketOf]), which one is read, and which one carries. What is sent and read is the links' own: a pass hands them one
 * [SendBatch] and takes one [ReceiveBatch], which are their records, and their results and refusals are the shared ones. A ticket that names
 * no link held here is no error: what is sent to it goes nowhere, a read of it finds nothing, and nothing is carried or closed.
 */
internal interface EndpointLinks {
    /**
     * Sends each pending datagram from the link [SendBatch.socketOf] names. What a link that does not carry refuses is dropped, never
     * reported: a probe's socket cannot fault the one carrying the connection. One that no longer carries is not written at all.
     */
    fun send(batch: SendBatch): BatchSent

    /**
     * Sends each pending datagram of [batch] that leaves from another link than the one that carries, as [send] does, and none of the one that
     * carries: for a batch that waits for room there, so that what other links can take never waits with it. It has no answer of its own here:
     * one that wraps another's links and left it out would hold back every other link's datagrams, and nothing would say so.
     */
    fun sendBesides(batch: SendBatch): Besides

    /**
     * Receives what waits on [ticket]'s link. [ReceiveBatch.room] says whether the link stopped short of what it was given: then it was
     * empty, and it is not read again until the poller signals it. The carrying link's answer is told as it is. What another one refuses is
     * for the timers, so it reads as nothing; the one refusal of it that is told is [DatagramRefusal.LinkRefusal.Closed]: its socket ended,
     * and is read empty.
     */
    fun receive(
        ticket: SocketTicket,
        into: ReceiveBatch,
    ): ReceiveResult

    /** Loop thread, once: the endpoint joined its loop, so a link that waits to run until then starts now. */
    fun placed() = Unit

    /** Asked after an unnamed error: does the carrying link's socket still work? */
    fun probe(): SocketProbe

    /**
     * Loop thread: opens the link [ticket] names, bound to [bind]'s address on a port of its own and connected to the same peer, pinned as
     * [pin] says. The carrying link is untouched: the peer sees a new path, and the old one carries until [carry]. How many are open at once is
     * for who asks: a connection makes one move at a time.
     */
    fun open(
        ticket: SocketTicket,
        bind: PeerKey,
        pin: SocketPin,
    ): Beside = Beside.Unsupported

    /**
     * Loop thread, each pass while an [open] answered [Beside.Arriving]: whether [ticket]'s link is ready.
     * [Beside.Opened] and [Beside.Refused] end the wait; [Beside.Arriving] says to ask again at the next wake.
     */
    fun settle(ticket: SocketTicket): Beside = Beside.Unsupported

    /**
     * Loop thread, with both links out of the poller: [ticket]'s open link carries from now on. The one that carried is left: it is still
     * read, written as [left] says ([LeftWrites.Never]: a datagram for its ticket goes nowhere), and [close] of its ticket closes it.
     */
    fun carry(
        ticket: SocketTicket,
        left: LeftWrites,
    ) = Unit

    /** Loop thread, with the link out of the poller: closes [ticket]'s link, open, left or still being made. The carrying one ends with [close]. */
    fun close(ticket: SocketTicket) = Unit

    /** Closes every link held here. */
    fun close(): SocketClosed
}

/** What an [EndpointLinks.open] did. */
internal sealed interface Beside {
    /** The link is open, its socket bound to [local]; the carrying one is unchanged. */
    class Opened(
        val local: PeerKey,
    ) : Beside

    /** No socket could be opened at the address: the carrying one is unchanged. */
    class Refused(
        val thrown: Thrown,
    ) : Beside

    /**
     * A socket is being made without waiting for it: [EndpointLinks.settle] says when it is ready, and wakes
     * the loop.
     */
    data object Arriving : Beside

    /** This kind of socket follows the device's paths by itself: no other one is opened. */
    data object Unsupported : Beside

    /** This kind of socket cannot be pinned to a network: none is opened, and the carrying one is unchanged. */
    data object Unpinnable : Beside
}

/** What became of the datagrams of one send. */
internal sealed interface BatchSent {
    /** The network took them all. */
    data object All : BatchSent

    /** The network took [taken] datagrams and refused the next for [why]; the rest stay in the batch. */
    class UpTo(
        val taken: Int,
        val why: DatagramRefusal,
    ) : BatchSent

    /**
     * The network took [taken] datagrams, and then the socket was closed because another one took its place while this send was under way:
     * the rest stay in the batch, and are sent again.
     */
    class Replaced(
        val taken: Int,
    ) : BatchSent
}

internal data object SocketClosed
