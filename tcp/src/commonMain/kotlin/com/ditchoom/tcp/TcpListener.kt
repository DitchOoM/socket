@file:OptIn(ExperimentalSansIoApi::class)

package com.ditchoom.tcp

import com.ditchoom.address.Port
import com.ditchoom.io.IoDsl
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.ScopeEnd
import com.ditchoom.sansio.UnfinishedWhy
import com.ditchoom.sansio.Watch
import com.ditchoom.sansio.Where
import com.ditchoom.sansio.tell
import com.ditchoom.transport.Accepted
import com.ditchoom.transport.ConnectionArrival
import com.ditchoom.transport.ConnectionScope
import com.ditchoom.transport.HandlerRunner
import com.ditchoom.transport.InternalSocketApi
import com.ditchoom.transport.LinkNames
import com.ditchoom.transport.OnThrow
import com.ditchoom.transport.Owned
import com.ditchoom.transport.Placed
import com.ditchoom.transport.Seating
import com.ditchoom.transport.ServedOnce
import com.ditchoom.transport.ShutdownReport
import com.ditchoom.transport.SlowStep
import com.ditchoom.transport.TransportConfig
import com.ditchoom.transport.handled
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.withContext
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.time.Duration

/**
 * Allocates the platform server socket, injecting [config] at allocation time. The config is applied
 * to every socket this server accepts (read/write policy, buffer factory, I/O tuning), so accepted
 * connections obey the same contract as client connections. Mirrors [TcpConnection.allocate].
 */
internal expect fun PlatformTcpListener.Companion.allocate(config: TcpConfig = TcpConfig.Default): PlatformTcpListener

/**
 * A TCP server bound to [port], from [bindTcp]. Every call suspends, never blocks a thread, and is safe from a main thread.
 * The server belongs to the owner that bound it: that owner's shutdown stops it accepting and ends the connections it owns.
 */
@IoDsl
@SubclassOptInRequired(InternalSocketApi::class)
interface TcpListener {
    /** The port bound: the one asked for, or the one the system picked for port 0. */
    val port: Port

    /**
     * Runs [handler] for every accepted connection, each in its own coroutine, with the connection as the receiver. Each
     * connection belongs to the owner [group] picks for it before its handler runs (by default [ConnectionArrival.owner]: the owner that
     * bound this server), and a throw out of [handler] ends it as that owner's [OnThrow] says ([OnThrow.Cut], a reset with no
     * close_notify, unless `owner.group(onThrow = ...)` sets another); the connection ends gracefully when its handler returns,
     * and with its owner. [onDrain] runs on a connection when its owner drains it, right before its graceful end: your own
     * "please move" for raw TCP. A throw out of [onDrain] is told to the observer (`ScopeDrainThrew`, naming the connection and
     * the cause) and changes nothing else: the goodbye follows whatever the owner's [OnThrow] says. A handler that throws ends
     * only its own connection, never the server. Handlers run on the config's workers ([TransportConfig.withWorkers]), wherever this is called
     * from, and never on the thread that accepts, reads or writes: one that blocks its thread holds up no other client. Returns once the server stopped accepting and every handler returned; cancel
     * it to stop. A connection whose owner already ended is closed, and its handler never runs.
     */
    suspend fun serve(
        group: (ConnectionArrival) -> ConnectionScope = { it.owner },
        onDrain: suspend TcpConnection.() -> Unit = {},
        handler: @IoDsl suspend TcpConnection.() -> Unit,
    )

    /**
     * Closes the listening socket: no new connection is accepted. The connections already accepted go on with their handlers
     * and their owners; nothing that was written to them is lost. Safe to call again.
     */
    suspend fun stopAccepting()

    /**
     * [serve] for a protocol above TCP that owns the connections itself, whose [handler] is the library's and runs on [on], not on the app's workers: [seat] says whom the socket belongs to, and gives [handler] what it is
     * to know about it.
     */
    @InternalSocketApi
    suspend fun <A> serveSeated(
        on: CoroutineDispatcher,
        seat: (ConnectionArrival) -> TcpSeat<A>,
        onDrain: suspend TcpConnection.() -> Unit = {},
        handler: suspend TcpConnection.(A) -> Unit,
    )

    companion object
}

/** The [owner] of an accepted socket, and what its handler is to know [about] it. */
@InternalSocketApi
class TcpSeat<out A>(
    val owner: ConnectionScope,
    val about: A,
)

@OptIn(ExperimentalAtomicApi::class)
internal class SocketServer(
    private val server: PlatformTcpListener,
    private val accepted: Flow<TcpConnection>,
    private val owner: ConnectionScope = standalone,
    override val onThrow: OnThrow = OnThrow.Cut,
    private val watch: Watch = Watch.Off,
    private val slowStep: SlowStep = SlowStep.Allowed,
    workers: CoroutineDispatcher = TransportConfig.Default.workers,
) : TcpListener,
    Owned {
    private val runner = HandlerRunner(workers)
    private val served = ServedOnce()
    private val place = AtomicReference<Placed?>(null)

    override val at: Where.Link = LinkNames.next("tcp-server")

    /** The place this server holds on its owner, once it has one. */
    fun placed(held: Placed) {
        place.store(held)
    }

    /** The port the bind got, read once while the listener is bound: it is still this listener's after it stopped accepting. */
    override val port: Port = server.port()

    override suspend fun serve(
        group: (ConnectionArrival) -> ConnectionScope,
        onDrain: suspend TcpConnection.() -> Unit,
        handler: suspend TcpConnection.() -> Unit,
    ) = serveSeated(runner.workers, { TcpSeat(group(it), Unit) }, onDrain) { handler() }

    override suspend fun <A> serveSeated(
        on: CoroutineDispatcher,
        seat: (ConnectionArrival) -> TcpSeat<A>,
        onDrain: suspend TcpConnection.() -> Unit,
        handler: suspend TcpConnection.(A) -> Unit,
    ) {
        served.served()
        runner.each(accepted, on, close = { it.closeInBackground() }, seat = {
            socket,
            number,
            ->
            seated(socket, number, seat, onDrain)
        }, handler = handler)
    }

    /** [socket] on the owner [seat] picks for it. */
    private suspend fun <A> seated(
        socket: TcpConnection,
        number: Long,
        seat: (ConnectionArrival) -> TcpSeat<A>,
        onDrain: suspend TcpConnection.() -> Unit,
    ): Seating<A> =
        handled(threw = { thrown ->
            socket.scopedReads.let { if (it is TcpReads) it.threw(thrown) }
            Seating.Refused
        }) {
            val at = observeAccepted(socket)
            val chosen = seat(ConnectionArrival(number, at, owner))
            val throws = if (chosen.owner === owner) onThrow else chosen.owner.onThrow
            val held = socket.takenOnto(chosen.owner, at, throws, onDrain) ?: return Seating.Ended
            // [held] is the same socket as its owner knows it, and ends it with the throw as the reason: its observer sees End.Threw.
            Seating.Held(chosen.about) { held.handlerThrew(it) }
        }

    override suspend fun stopAccepting() {
        neverServedIfSo()
        server.close()
        // A server that stopped on its own leaves its owner; the connections it accepted stay with theirs.
        place.exchange(null)?.let { owner.leave(it) }
    }

    private fun neverServedIfSo() = served.ended(watch, at) { port }

    /**
     * The owner's end: no new connection; the connections the server accepted end with the owner (or their groups) themselves.
     * May it say Confirmed? Yes: a listener sends no byte of its own, so nothing of it can be missing (the fact is that it holds none).
     */
    override suspend fun endGracefully(
        by: ScopeEnd,
        within: Duration,
    ): ShutdownReport {
        neverServedIfSo()
        server.close()
        return ShutdownReport.Clean.Confirmed
    }

    override suspend fun endImmediately(
        by: ScopeEnd,
        why: UnfinishedWhy,
    ): ShutdownReport {
        neverServedIfSo()
        withContext(NonCancellable) { server.close() }
        return ShutdownReport.Clean.Confirmed
    }

    /** Tells the observer, when one watches, that [socket] was accepted, and arms its end; answers what its facts are named by. */
    private suspend fun observeAccepted(socket: TcpConnection): Where.Link {
        val reads = socket.scopedReads as? TcpReads
        if (watch !is Watch.On) return LinkNames.next("tcp")
        val at = LinkNames.next("tcp")
        val remotePort = socket.ends.remote.numberInFacts()
        watch.tell { Accepted(remotePort, at) }
        reads?.observe(watch, at, Tcp, slowStep)
        return at
    }

    override fun toString(): String = "TcpListener($server)"
}

/** [allocate] for a plain (no TLS, default options) listener over [config]. */
internal fun PlatformTcpListener.Companion.allocate(config: com.ditchoom.transport.TransportConfig): PlatformTcpListener =
    allocate(TcpConfig.server(config))
