@file:OptIn(InternalSocketApi::class, ExperimentalSansIoApi::class)

package com.ditchoom.tcp

import com.ditchoom.address.Port
import com.ditchoom.io.IoDsl
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.ScopeEnd
import com.ditchoom.sansio.Watch
import com.ditchoom.sansio.Where
import com.ditchoom.sansio.tell
import com.ditchoom.transport.Accepted
import com.ditchoom.transport.ConnectionScope
import com.ditchoom.transport.InternalSocketApi
import com.ditchoom.transport.LinkNames
import com.ditchoom.transport.OnThrow
import com.ditchoom.transport.Owned
import com.ditchoom.transport.OwnedEnd
import com.ditchoom.transport.Placed
import com.ditchoom.transport.SlowStep
import com.ditchoom.transport.TransportConfig
import com.ditchoom.transport.UnfinishedWhy
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.concurrent.atomics.AtomicLong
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
 * One accepted connection, before its handler runs: what [TcpListener.serve]'s `group` chooses an owner by. The connection
 * is not handed to the chooser: it belongs to no owner yet.
 */
class Accept internal constructor(
    /** 0 for the first connection this server accepted, then 1, 2, and so on. */
    val number: Long,
    /** What the connection's facts are named by (`tcp#12`). */
    val at: Where.Link,
    /** The owner that bound the server: where a connection goes unless `group` says otherwise. */
    val owner: ConnectionScope,
) {
    override fun toString(): String = "Accept(#$number, $at)"
}

/**
 * A TCP server bound to [port], from [bindTcp]. Every call suspends, never blocks a thread, and is safe from a main thread.
 * The server belongs to the owner that bound it: that owner's shutdown stops it accepting and ends the connections it owns.
 */
@IoDsl
interface TcpListener {
    /** The port bound: the one asked for, or the one the system picked for port 0. */
    val port: Port

    /**
     * Runs [handler] for every accepted connection, each in its own coroutine, with the connection as the receiver. Each
     * connection belongs to the owner [group] picks for it before its handler runs (by default [Accept.owner]: the owner that
     * bound this server), and a throw out of [handler] ends it as that owner's [OnThrow] says ([OnThrow.Cut], a reset with no
     * close_notify, unless `owner.group(onThrow = ...)` sets another); the connection ends gracefully when its handler returns,
     * and with its owner. [onDrain] runs on a connection when its owner drains it, right before its graceful end: your own
     * "please move" for raw TCP. A throw out of [onDrain] is told to the observer (`ScopeDrainThrew`, naming the connection and
     * the cause) and changes nothing else: the goodbye follows whatever the owner's [OnThrow] says. A handler that throws ends
     * only its own connection, never the server. Returns once the server stopped accepting and every handler returned; cancel
     * it to stop. A connection whose owner already ended is closed, and its handler never runs.
     */
    suspend fun serve(
        group: (Accept) -> ConnectionScope = { it.owner },
        onDrain: suspend TcpConnection.() -> Unit = {},
        handler: @IoDsl suspend TcpConnection.() -> Unit,
    )

    /**
     * Closes the listening socket: no new connection is accepted. The connections already accepted go on with their handlers
     * and their owners; nothing that was written to them is lost. Safe to call again.
     */
    suspend fun stopAccepting()

    companion object
}

@OptIn(ExperimentalAtomicApi::class)
internal class SocketServer(
    private val server: PlatformTcpListener,
    private val accepted: Flow<TcpConnection>,
    private val owner: ConnectionScope = standalone,
    override val onThrow: OnThrow = OnThrow.Cut,
    private val watch: Watch = Watch.Off,
    private val slowStep: SlowStep = SlowStep.Allowed,
) : TcpListener,
    Owned {
    private val numbers = AtomicLong(0L)
    private val place = AtomicReference<Placed?>(null)

    override val at: Where.Link = LinkNames.next("tcp-server")

    /** The place this server holds on its owner, once it has one. */
    fun placed(held: Placed) {
        place.store(held)
    }

    /** The port the bind got, read once while the listener is bound: it is still this listener's after it stopped accepting. */
    override val port: Port = server.port()

    override suspend fun serve(
        group: (Accept) -> ConnectionScope,
        onDrain: suspend TcpConnection.() -> Unit,
        handler: suspend TcpConnection.() -> Unit,
    ) = coroutineScope {
        accepted.collect { socket ->
            // ATOMIC: the accept has delivered a socket nobody else closes, so the handler's coroutine starts, and its
            // `finally` closes it, even when the server is stopped before it was first dispatched. A default start of a
            // coroutine cancelled first never runs its body: the socket stayed open, counted by the Linux ring.
            launch(start = CoroutineStart.ATOMIC) {
                var held: OwnedTcp? = null
                var refused = false
                var ending = HandlerEnding.Cancelled
                try {
                    val at = observeAccepted(socket)
                    val chosen = group(Accept(numbers.fetchAndAdd(1L), at, owner))
                    held = socket.takenOnto(chosen, at, if (chosen === owner) onThrow else chosen.onThrow, onDrain)
                    if (held == null) {
                        // The owner ended first: the connection was closed for it, and its handler never runs.
                        refused = true
                        return@launch
                    }
                    socket.handler()
                    ending = HandlerEnding.Returned
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Throwable) {
                    // The handler's own throw ends its connection, never the server: its observer sees End.Threw.
                    ending = HandlerEnding.Threw
                    if (held != null) held.handlerThrew(e) else socket.scopedReads.let { if (it is TcpReads) it.threw(e) }
                } finally {
                    // A close finishes under a cancel on every platform (CloseUnderCancellationTests).
                    if (!refused && !(ending == HandlerEnding.Threw && held != null)) withContext(NonCancellable) { socket.close() }
                }
            }
        }
    }

    override suspend fun stopAccepting() {
        server.close()
        // A server that stopped on its own leaves its owner; the connections it accepted stay with theirs.
        place.exchange(null)?.let { owner.leave(it) }
    }

    /** The owner's end: no new connection; the connections the server accepted end with the owner (or their groups) themselves. */
    override suspend fun endGracefully(
        by: ScopeEnd,
        within: Duration,
    ): OwnedEnd {
        server.close()
        return OwnedEnd.Clean
    }

    override suspend fun endImmediately(
        by: ScopeEnd,
        why: UnfinishedWhy,
    ): OwnedEnd {
        withContext(NonCancellable) { server.close() }
        return OwnedEnd.Clean
    }

    /** Tells the observer, when one watches, that [socket] was accepted, and arms its end; answers what its facts are named by. */
    private suspend fun observeAccepted(socket: TcpConnection): Where.Link {
        val reads = socket.scopedReads as? TcpReads
        if (watch !is Watch.On) return LinkNames.next("tcp")
        val at = LinkNames.next("tcp")
        val remotePort = socket.remotePort()
        watch.tell { Accepted(remotePort, at) }
        reads?.observe(watch, at, Tcp, slowStep)
        return at
    }

    override fun toString(): String = "TcpListener($server)"
}

private enum class HandlerEnding { Returned, Cancelled, Threw }

/** [allocate] for a plain (no TLS, default options) listener over [config]. */
internal fun PlatformTcpListener.Companion.allocate(config: com.ditchoom.transport.TransportConfig): PlatformTcpListener =
    allocate(TcpConfig.server(config))
