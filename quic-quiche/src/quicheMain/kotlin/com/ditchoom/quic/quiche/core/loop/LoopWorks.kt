package com.ditchoom.quic.quiche.core.loop

import com.ditchoom.io.datagram.PeerKey
import com.ditchoom.io.loop.LoopPort
import com.ditchoom.network.NetworkId
import com.ditchoom.quic.quiche.core.life.ConnEnd
import com.ditchoom.quic.quiche.core.sched.LoopWork
import com.ditchoom.quic.quiche.core.time.RttPrior
import com.ditchoom.quic.quiche.core.udp.LeftSocket
import com.ditchoom.quic.quiche.core.udp.SocketPin
import com.ditchoom.quic.quiche.core.udp.SocketTicket
import kotlinx.coroutines.Runnable

/** Wakes the loop when a socket died on another thread: the next pass sees the socket's health. One per socket. */
internal class SocketDiedNotice : LoopWork() {
    override fun run(port: LoopPort<LoopWork, ConnEnd>) = Unit

    override fun gone(end: ConnEnd) = Unit
}

/** Loop work: a new connection's socket joins the loop. */
internal class PlaceWork(
    private val loop: Loop,
    private val endpoint: Endpoint,
) : LoopWork() {
    override fun run(port: LoopPort<LoopWork, ConnEnd>) = loop.attach(endpoint)

    override fun gone(end: ConnEnd) = endpoint.loopEnded(end, loop.poller, loop)
}

/** Loop work: the socket [ticket] names has its address on [network] now; a ticket that no longer carries is a no-op. */
internal class RehomeWork(
    private val loop: Loop,
    private val endpoint: Endpoint,
    private val ticket: SocketTicket,
    private val network: NetworkId,
    private val telling: Telling,
) : LoopWork() {
    override fun run(port: LoopPort<LoopWork, ConnEnd>) = endpoint.rehome(loop.poller, loop, ticket, network, telling)

    override fun gone(end: ConnEnd) = Unit
}

/** Any thread: [endpoint]'s socket [ticket] names has its address on [network] now (see [Endpoint.rehome]). */
internal fun Loop.rehome(
    endpoint: Endpoint,
    ticket: SocketTicket,
    network: NetworkId,
    telling: Telling = Telling.Connection,
) = port.submit(RehomeWork(this, endpoint, ticket, network, telling))

/**
 * Any thread: [endpoint] opens a socket, named [ticket], beside the carrying one, on [bind]'s address, a new local endpoint on
 * [network], pinned as [pin] says (see [Endpoint.ask]).
 */
internal fun Loop.move(
    endpoint: Endpoint,
    ticket: SocketTicket,
    bind: PeerKey,
    prior: RttPrior,
    network: NetworkId,
    pin: SocketPin = SocketPin.Default,
) = port.submit(MoveWork(this, endpoint, ticket, bind, prior, network, pin))

/** Any thread: [endpoint]'s socket [ticket] names carries from now on, and the one it leaves is as [left] says until an event ends it. */
internal fun Loop.promote(
    endpoint: Endpoint,
    ticket: SocketTicket,
    left: LeftSocket = LeftSocket.ReadOnly,
) = port.submit(PromoteWork(this, endpoint, ticket, left))

/** Any thread: [endpoint]'s socket [ticket] names, opened for a move, stays open without one (see [Endpoint.ask]). */
internal fun Loop.keepBeside(
    endpoint: Endpoint,
    ticket: SocketTicket,
) = port.submit(KeepBesideWork(this, endpoint, ticket))

/** Any thread: [endpoint]'s socket [ticket] names, which does not carry, is closed (see [Endpoint.ask]). */
internal fun Loop.closeBeside(
    endpoint: Endpoint,
    ticket: SocketTicket,
) = port.submit(CloseBesideWork(this, endpoint, ticket))

/** Loop work: a socket, named [ticket], is opened beside the carrying one, on a new local address. */
internal class MoveWork(
    private val loop: Loop,
    private val endpoint: Endpoint,
    private val ticket: SocketTicket,
    private val bind: PeerKey,
    private val prior: RttPrior,
    private val network: NetworkId,
    private val pin: SocketPin,
) : LoopWork() {
    override fun run(port: LoopPort<LoopWork, ConnEnd>) =
        endpoint.ask(MoveEvent.OpenBeside(ticket, bind, prior, network, pin), loop.poller, loop)

    override fun gone(end: ConnEnd) = Unit
}

/** Loop work: the socket [ticket] names carries from now on; a stale ticket is a no-op. */
internal class PromoteWork(
    private val loop: Loop,
    private val endpoint: Endpoint,
    private val ticket: SocketTicket,
    private val left: LeftSocket,
) : LoopWork() {
    override fun run(port: LoopPort<LoopWork, ConnEnd>) = endpoint.promote(loop.poller, loop, ticket, left)

    override fun gone(end: ConnEnd) = Unit
}

/** Loop work: the socket [ticket] names stays open beside the carrying one, no move being open for it; a stale ticket is a no-op. */
internal class KeepBesideWork(
    private val loop: Loop,
    private val endpoint: Endpoint,
    private val ticket: SocketTicket,
) : LoopWork() {
    override fun run(port: LoopPort<LoopWork, ConnEnd>) = endpoint.ask(MoveEvent.KeepBeside(ticket), loop.poller, loop)

    override fun gone(end: ConnEnd) = Unit
}

/** Loop work: the socket [ticket] names, which does not carry, is closed; a stale ticket is a no-op. */
internal class CloseBesideWork(
    private val loop: Loop,
    private val endpoint: Endpoint,
    private val ticket: SocketTicket,
) : LoopWork() {
    override fun run(port: LoopPort<LoopWork, ConnEnd>) = endpoint.ask(MoveEvent.CloseBeside(ticket), loop.poller, loop)

    override fun gone(end: ConnEnd) = Unit
}

/** Loop work: the loop's owner stops it. */
internal class StopWork(
    private val loop: Loop,
    private val then: Runnable,
) : LoopWork() {
    override fun run(port: LoopPort<LoopWork, ConnEnd>) = loop.beginClosing(then)

    override fun gone(end: ConnEnd) = then.run()
}

/** How a loop's stop went. Every step runs once whatever an earlier one threw; the first failure is kept. */
internal sealed interface StopOutcome {
    data object Clean : StopOutcome

    class Failed(
        val first: Throwable,
    ) : StopOutcome

    /** It had stopped already: nothing was released. */
    data object AlreadyStopped : StopOutcome
}
