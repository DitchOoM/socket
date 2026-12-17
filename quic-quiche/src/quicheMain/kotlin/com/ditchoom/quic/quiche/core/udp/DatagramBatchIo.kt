package com.ditchoom.quic.quiche.core.udp

import com.ditchoom.quic.quiche.PathKey

/**
 * A socket owned by one loop, with at most one more beside it while a client moves: the carrying socket, and a second
 * one opened on another address whose path is being probed. Never blocks.
 *
 * A pass hands the network one [SendBatch] and takes one [ReceiveBatch] per wake. The core does not know which
 * implementation is in use; a socket's [capability] only ever steps down. The io never sees a platform buffer:
 * batches hold [NativeBytes].
 */
internal interface DatagramBatchIo {
    val capability: BatchCapability

    /**
     * Sends each pending datagram from the socket [SendBatch.socketOf] names. A datagram for a socket this io does not
     * hold (one closed or never opened) is taken and goes nowhere. What the second socket refuses is dropped, never
     * reported: a probe's socket cannot fault the one carrying the connection.
     */
    fun send(batch: SendBatch): SendBatchResult

    /** Receives what waits on the carrying socket. */
    fun receive(into: ReceiveBatch): ReceiveBatchResult

    /** Receives what waits on the second socket, while one is open or left. */
    fun receiveSecond(into: ReceiveBatch): ReceiveBatchResult = ReceiveBatchResult.Nothing

    /** Receives what waits on [sibling], a socket a server's listener opened beside itself. */
    fun receiveOn(
        sibling: Sibling,
        into: ReceiveBatch,
    ): ReceiveBatchResult = ReceiveBatchResult.Nothing

    /** What opens sockets beside a server's listener on this io's stack: nothing, unless its stack has siblings. */
    fun maker(): SocketMaker = SocketMaker.None

    /** Loop thread, once: the endpoint joined its loop, so an io that waits to run until then starts now. */
    fun placed() = Unit

    /** Asked after an unnamed error: does the socket still work? */
    fun probe(): SocketProbe

    /**
     * Loop thread, with the socket out of the poller: opens a socket bound to the same local address and port,
     * connected to the same peer, on whatever network carries that address now, and closes the carrying one once the new
     * one holds the address (the kernel lets both bind for that moment). The 4-tuple is unchanged, so the peer sees the
     * same path. A send racing the swap is answered [UdpError.Replaced]. A new socket that cannot be opened leaves the
     * carrying one as it was: [Reopened.Kept]. Darwin's kernel refuses the second connected socket on the old one's 4-tuple,
     * so there (and on JVM hosts other than Linux) the carrying one is closed first and a refusal is [Reopened.Refused].
     */
    fun reopen(): Reopened

    /**
     * Loop thread, with the second socket out of the poller: [reopen] for the second socket, which holds the address
     * the connection is moving to and so the one a changed network carries now.
     */
    fun reopenSecond(): Reopened = Reopened.SameEndpoint

    /**
     * Loop thread: opens one beside the carrying socket, bound to [bind]'s address on a port of its own and connected
     * to the same peer, pinned as [pin] says, and names it [ticket]; a second one still open is closed first, so there
     * are never three. The carrying socket is untouched: the peer sees a new path, and the old one carries until the
     * second is promoted.
     */
    fun openBeside(
        bind: PathKey,
        ticket: SocketTicket,
        pin: SocketPin,
    ): Beside = Beside.Unsupported

    /**
     * Loop thread, each pass while an [openBeside] answered [Beside.Arriving]: whether the second socket is ready.
     * [Beside.Opened] and [Beside.Refused] end the wait; [Beside.Arriving] says to ask again at the next wake.
     */
    fun settleBeside(): Beside = Beside.Unsupported

    /**
     * Loop thread, with the sockets out of the poller: the second socket carries from now on, and the old one is the
     * second, left: [receiveSecond] reads it, nothing is ever sent from it (a datagram for its ticket goes nowhere), and
     * [closeSecond] closes it.
     */
    fun promote() = Unit

    /** Loop thread, with the second socket out of the poller: closes the second socket, the one being made, or a left one. */
    fun closeSecond() = Unit

    /** Closes every socket this io holds. */
    fun close(): SocketClosed
}

/** What a [DatagramBatchIo.openBeside] did. */
internal sealed interface Beside {
    /** A second socket is bound to [local]; the carrying one is unchanged. */
    class Opened(
        val local: PathKey,
    ) : Beside

    /** No socket could be opened at the address: the carrying one is unchanged. */
    class Refused(
        val thrown: Thrown,
    ) : Beside

    /**
     * A socket is being made without waiting for it: [DatagramBatchIo.settleBeside] says when it is ready, and wakes
     * the loop.
     */
    data object Arriving : Beside

    /** This kind of socket follows the device's paths by itself: no second one is opened. */
    data object Unsupported : Beside

    /** This kind of socket cannot be pinned to a network: none is opened, and the carrying one is unchanged. */
    data object Unpinnable : Beside
}

/** What a [DatagramBatchIo.reopen] did. */
internal sealed interface Reopened {
    /** A new socket holds the same local address and port. */
    data object SameEndpoint : Reopened

    /**
     * No socket could be opened there again, and the old one is untouched and still carries. A network report that asked
     * for the reopen is a hint, so this ends nothing: the connection probes the socket it has.
     */
    class Kept(
        val thrown: Thrown,
    ) : Reopened

    /** The old socket cannot carry any more (it is closed), and no socket could be opened in its place. */
    class Refused(
        val thrown: Thrown,
    ) : Reopened
}

internal sealed interface BatchCapability {
    data object OneByOne : BatchCapability

    /** `sendmmsg` / `recvmmsg`. */
    class Multi(
        val maxDatagrams: Int,
    ) : BatchCapability

    /** `UDP_SEGMENT` / `UDP_GRO`. */
    class Segmented(
        val maxDatagrams: Int,
        val send: Gso,
        val receive: Gro,
    ) : BatchCapability
}

internal sealed interface Gso {
    data object Off : Gso

    class On(
        val maxSegments: Int,
    ) : Gso
}

internal enum class Gro { Off, On }

internal sealed interface SendBatchResult {
    data object AllTaken : SendBatchResult

    /** The network took [taken] datagrams and refused the next for [why]; the rest stay in the batch. */
    class Partial(
        val taken: Int,
        val why: UdpError,
    ) : SendBatchResult
}

internal sealed interface ReceiveBatchResult {
    /**
     * Datagrams were read: the batch holds the whole ones ([ReceiveBatch.count], possibly none) and counted the ones
     * larger than a slot ([ReceiveBatch.takeTruncated]); more may wait.
     */
    data object Got : ReceiveBatchResult

    /**
     * Like [Got], and whole messages still wait inside the io, where the poller cannot see them: the loop must read
     * again before it sleeps, with no new datagram needed.
     */
    data object GotWithBacklog : ReceiveBatchResult

    /**
     * Like [Got], and the read stopped short of the datagrams it had room for: the socket was empty when it ended, so the
     * loop does not read again until the poller signals the socket (it is level-triggered: a datagram that came after
     * the read signals it).
     */
    data object GotLast : ReceiveBatchResult

    /** Nothing waiting, or no buffer free to receive into. */
    data object Nothing : ReceiveBatchResult

    class Failed(
        val error: UdpError,
    ) : ReceiveBatchResult
}

internal data object SocketClosed
