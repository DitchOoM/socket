package com.ditchoom.quic

import com.ditchoom.address.Port
import com.ditchoom.io.Deadline
import com.ditchoom.io.IoDsl
import com.ditchoom.outcome.Value
import com.ditchoom.transport.ConnectionArrival
import com.ditchoom.transport.ConnectionScope
import com.ditchoom.transport.DeviceNetwork
import com.ditchoom.transport.InternalSocketApi
import com.ditchoom.transport.OnThrow
import com.ditchoom.transport.ShutdownReport
import com.ditchoom.transport.TransportFailure

/**
 * What a connect came to: the connection, or for the block form what the block made of it, with how the race over the
 * peer's candidates went; or why there is no connection. No outcome of a connect is an exception.
 */
@InternalQuicApi
sealed interface QuicConnect<out T> {
    /**
     * The handshake completed with the candidate [race] names; [value] is the connection, or the block's value. A
     * server that closed right after its handshake hands over a connection already ended: what the handshake settled
     * stays readable, and its first call answers the end.
     */
    @Value
    class Connected<out T>(
        val value: T,
        val race: QuicCandidateRace,
    ) : QuicConnect<T> {
        override fun toString(): String = "Connected($value, $race)"
    }

    /** Why there is no connection. */
    sealed interface NotConnected : QuicConnect<Nothing>

    /** The attempt sent no handshake. [refusal] says which option or identity could not be used. */
    @Value
    class Refused(
        val refusal: QuicRefusal,
    ) : NotConnected {
        override fun toString(): String = "Refused($refusal)"
    }

    /** The peer's name came to no address, for [why]: nothing was dialled. */
    @Value
    class NameNotResolved(
        val why: TransportFailure.UnknownHost,
    ) : NotConnected {
        override fun toString(): String = "NameNotResolved(${why.description})"
    }

    /** The config's [com.ditchoom.transport.DialCheck] allowed none of the peer's addresses, so none was dialled: [refusal] is the last one's. */
    @Value
    class NotAllowed(
        val refusal: TransportFailure.Connect.NotAllowed,
    ) : NotConnected {
        override fun toString(): String = "NotAllowed(${refusal.why} at ${refusal.dialed})"
    }

    /** The connect may use only some networks (`withNetworks`) and got none of them, as [failure] says: nothing was sent. */
    @Value
    class NoAllowedNetwork(
        val failure: TransportFailure.Connect.NoAllowedNetwork,
    ) : NotConnected {
        override fun toString(): String = "NoAllowedNetwork(${failure.why} for ${failure.dialed})"
    }

    /**
     * No candidate's handshake completed: [end] is how the last one attempted ended. A server certificate the check
     * refused ends as the CONNECTION_CLOSE sent for it; no route to any address as [QuicConnectionEnd.Network.Gone.NoPathLeft]; a 0-RTT the server rejected and could not be replayed, as
     * [QuicConnectionEnd.Refused.EarlyData]. A handshake its own side refused as it completed (a peer transport
     * parameter, say) did not complete. [network] is what the device says of its network where the peer had no way: an engine over the
     * system's sockets asks it, one over a fake network does not.
     */
    @Value
    class Failed(
        val end: QuicConnectionEnd,
        val network: DeviceNetwork = DeviceNetwork.Unsaid,
    ) : NotConnected {
        override fun toString(): String = "Failed($end)"
    }
}

/** [connected] of the connection or the block's value, or [notConnected] of why there is none. */
@InternalQuicApi inline fun <T, X> QuicConnect<T>.fold(
    connected: (T) -> X,
    notConnected: (QuicConnect.NotConnected) -> X,
): X =
    when (this) {
        is QuicConnect.Connected -> connected(value)
        is QuicConnect.NotConnected -> notConnected(this)
    }

/** The connection or the block's value, or what [onNotConnected] makes of why there is none; it may leave instead. */
@InternalQuicApi inline fun <R, T : R> QuicConnect<T>.getOrElse(onNotConnected: (QuicConnect.NotConnected) -> R): R =
    fold(
        { it },
        onNotConnected,
    )

/** What a serve came to: the listener, or for the block form the block's value; or why nothing is served. */
@InternalQuicApi
sealed interface QuicServe<out T> {
    @Value
    class Serving<out T>(
        val value: T,
    ) : QuicServe<T> {
        override fun toString(): String = "Serving($value)"
    }

    /** Why nothing is served. */
    sealed interface NotServing : QuicServe<Nothing>

    /** Nothing was opened: [refusal] says which option value cannot be honoured here. */
    @Value
    class Refused(
        val refusal: QuicRefusal,
    ) : NotServing {
        override fun toString(): String = "Refused($refusal)"
    }

    /** The listener's socket could not be opened as [fault] says: the address is in use, say, or not this host's. */
    @Value
    class Failed(
        val fault: QuicSocketFault,
    ) : NotServing {
        override fun toString(): String = "Failed($fault)"
    }
}

/** [serving] of the listener or the block's value, or [notServing] of why nothing is served. */
@InternalQuicApi inline fun <T, X> QuicServe<T>.fold(
    serving: (T) -> X,
    notServing: (QuicServe.NotServing) -> X,
): X =
    when (this) {
        is QuicServe.Serving -> serving(value)
        is QuicServe.NotServing -> notServing(this)
    }

/** The listener or the block's value, or what [onNotServing] makes of why nothing is served; it may leave instead. */
@InternalQuicApi inline fun <R, T : R> QuicServe<T>.getOrElse(onNotServing: (QuicServe.NotServing) -> R): R = fold({ it }, onNotServing)

/**
 * A bound QUIC server, from `bindQuic`. Every call suspends, never blocks a thread, and is safe from a
 * main thread.
 *
 * [C] is what its connections are, and says whether the server accepts 0-RTT: a server bound with [EarlyData.Accepted] has
 * [EarlyQuicConnection]s, which can hand over a stream whose bytes may be a replay; every other server has [QuicConnection]s, which cannot.
 *
 * Its connections come either through [accept], one at a time, or through [serve], which runs a block per connection;
 * use one of the two.
 */
@IoDsl
@SubclassOptInRequired(InternalSocketApi::class)
interface QuicListener<out C : QuicConnection> {
    /** The UDP port the listener is bound to; never 0, whatever [com.ditchoom.address.LocalPort] it was asked for. */
    val port: Port

    /**
     * Waits for the next connection whose handshake completed, or whose client's 0-RTT was accepted, for as long as [wait] allows:
     * [Deadline.UntilClosed] waits until the listener stops accepting; past a [Deadline.Within] the answer is [QuicAccept.DeadlinePassed], no
     * connection is lost by it, and the next call goes on where this one stopped. A connection that is there already is answered whatever
     * [wait] says, so `Deadline.Within(Duration.ZERO)` takes one without waiting. A call that is cancelled while it waits
     * takes no connection: it is there for the next one. A connection that ends while nobody accepts it is still answered when it received
     * streams or datagrams nobody read: they can be read, and then its end is told. One with nothing to read is gone a short time after its end,
     * and one whose client closes at once may never be answered, also while a call waits here: do not count accepts against connects.
     * What such ended connections hold is bounded: one that ends past the bound is let go, and the observer is told ([EndedConnectionLetGo]).
     * [QuicServerOptions.acceptQueue] has the numbers.
     *
     * Give the time limit to [wait], never to a `withTimeout` around this call: when that one's time is up as the answer comes back, it drops the
     * answer, and that connection stays open, with nobody to use it, until its peer closes it or its owner ends.
     */
    suspend fun accept(wait: Deadline): QuicAccept<C>

    /**
     * Runs [handler] once for every connection, with the connection as its receiver. Each connection belongs to the owner
     * [group] picks for it before its handler runs (by default [ConnectionArrival.owner]: the owner that bound this listener), and
     * a throw out of [handler] ends it as that owner's [OnThrow] says (`owner.group(onThrow = ...)` sets one for a group). When
     * [handler] returns or throws, its connection's open plain-form streams are reset and the connection closes: gracefully
     * after a return, at once after a throw under [OnThrow.Cut]. [onDrain] runs on a connection when its owner drains it, right
     * before its graceful end: your own "please move" for raw QUIC (HTTP/3 and WebTransport say theirs on the wire themselves). A throw out
     * of [onDrain] is told to the observer (`ScopeDrainThrew`, naming the connection and the cause) and changes nothing else: the
     * goodbye follows whatever the owner's [OnThrow] says.
     * A handler that throws ends only its own connection. Returns once the listener closed and every handler returned.
     *
     * Cancelling this ends the handlers and their connections, and leaves the port open: the listener can be served again, and closes with its owner.
     * A TCP listener closes when its `serve` is cancelled.
     *
     * Handlers run concurrently and not on one thread or loop: two connections' handlers may run on different threads, and one
     * connection's may move between threads at each suspension. Nothing a handler keeps may rely on a thread (no thread-confined
     * state, no thread-local, no "the loop" of another connection); state shared between handlers is the handler author's to
     * guard, as with any two coroutines.
     */
    suspend fun serve(
        group: (ConnectionArrival) -> ConnectionScope = { it.owner },
        onDrain: suspend C.() -> Unit = {},
        handler: @IoDsl suspend C.() -> Unit,
    )

    /**
     * Stops accepting: a new client's Initial is dropped, and [accept] answers what was offered already, then
     * [QuicAccept.StoppedAccepting]. The connections it has go on, and the port stays bound for them until their owner ends. Ends
     * [serve] once every handler returned.
     */
    suspend fun stopAccepting()

    /**
     * The one full close an implementation gives: stops accepting, closes every connection and the socket. The close is the
     * graceful one the server was configured with (`QuicCloseLinger`): a connection whose peer vanished never acknowledges, so
     * it holds this call up to that limit. To end at once, end the listener's owner instead: `ConnectionScope.shutdown(Shutdown.Immediate)`
     * closes every connection it owns without a wait and then the socket (a graceful `shutdown` or `drain` is the other choice,
     * the caller's); see `OwnedQuicListenerEndTests` and `RollingDeployQuicheVirtualTests`.
     *
     * The last datagrams have until that limit, and a second, to leave: what a socket that takes nothing kept by then is dropped, and the answer says
     * how many they were.
     */
    @InternalQuicApi
    suspend fun closeAll(): ShutdownReport

    companion object
}

/** What a [QuicListener.accept] came to. */
sealed interface QuicAccept<out C : QuicConnection> {
    /** The next connection. */
    @Value
    class Accepted<out C : QuicConnection>(
        val connection: C,
    ) : QuicAccept<C> {
        override fun toString(): String = "Accepted($connection)"
    }

    /** No connection came before the call's [Deadline] passed. The listener goes on, and one that comes now is the next call's. */
    data object DeadlinePassed : QuicAccept<Nothing>

    /** The listener stopped accepting ([QuicListener.stopAccepting], or it closed): no connection comes any more. */
    data object StoppedAccepting : QuicAccept<Nothing>
}
