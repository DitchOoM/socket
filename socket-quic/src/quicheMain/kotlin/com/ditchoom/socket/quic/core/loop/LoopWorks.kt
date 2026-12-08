package com.ditchoom.socket.quic.core.loop

import com.ditchoom.socket.loop.LoopPort
import com.ditchoom.socket.loop.Span
import com.ditchoom.socket.quic.PathKey
import com.ditchoom.socket.quic.core.life.ConnEnd
import com.ditchoom.socket.quic.core.sched.LoopWork
import com.ditchoom.socket.quic.core.time.RttPrior
import com.ditchoom.socket.quic.core.udp.SocketPin
import com.ditchoom.socket.quic.core.udp.SocketTicket
import com.ditchoom.socket.transport.NetworkId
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
) : LoopWork() {
    override fun run(port: LoopPort<LoopWork, ConnEnd>) = endpoint.rehome(loop.poller, loop, ticket, network)

    override fun gone(end: ConnEnd) = Unit
}

/** Any thread: [endpoint]'s socket [ticket] names has its address on [network] now (see [Endpoint.rehome]). */
internal fun Loop.rehome(
    endpoint: Endpoint,
    ticket: SocketTicket,
    network: NetworkId,
) = port.submit(RehomeWork(this, endpoint, ticket, network))

/**
 * Any thread: [endpoint] opens a second socket, named [ticket], on [bind]'s address, a new local endpoint on
 * [network], pinned as [pin] says (see [Endpoint.move]).
 */
internal fun Loop.move(
    endpoint: Endpoint,
    ticket: SocketTicket,
    bind: PathKey,
    prior: RttPrior,
    network: NetworkId,
    pin: SocketPin = SocketPin.Default,
) = port.submit(MoveWork(this, endpoint, ticket, bind, prior, network, pin))

/** Any thread: [endpoint]'s second socket [ticket] names carries from now on, the left one read for [drain]. */
internal fun Loop.promote(
    endpoint: Endpoint,
    ticket: SocketTicket,
    drain: Span,
) = port.submit(PromoteWork(this, endpoint, ticket, drain))

/** Any thread: [endpoint]'s second socket [ticket] names is closed (see [Endpoint.closeSecond]). */
internal fun Loop.closeSecond(
    endpoint: Endpoint,
    ticket: SocketTicket,
) = port.submit(CloseSecondWork(this, endpoint, ticket))

/** Loop work: a second socket, named [ticket], is opened beside the carrying one, on a new local address. */
internal class MoveWork(
    private val loop: Loop,
    private val endpoint: Endpoint,
    private val ticket: SocketTicket,
    private val bind: PathKey,
    private val prior: RttPrior,
    private val network: NetworkId,
    private val pin: SocketPin,
) : LoopWork() {
    override fun run(port: LoopPort<LoopWork, ConnEnd>) =
        endpoint.ask(MoveEvent.OpenBeside(ticket, bind, prior, network, pin), loop.poller, loop)

    override fun gone(end: ConnEnd) = Unit
}

/** Loop work: the second socket [ticket] names carries from now on; a stale ticket is a no-op. */
internal class PromoteWork(
    private val loop: Loop,
    private val endpoint: Endpoint,
    private val ticket: SocketTicket,
    private val drain: Span,
) : LoopWork() {
    override fun run(port: LoopPort<LoopWork, ConnEnd>) = endpoint.promote(loop.poller, loop, ticket, drain)

    override fun gone(end: ConnEnd) = Unit
}

/** Loop work: the second socket [ticket] names is closed; a stale ticket is a no-op. */
internal class CloseSecondWork(
    private val loop: Loop,
    private val endpoint: Endpoint,
    private val ticket: SocketTicket,
) : LoopWork() {
    override fun run(port: LoopPort<LoopWork, ConnEnd>) = endpoint.ask(MoveEvent.CloseSecond(ticket), loop.poller, loop)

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
