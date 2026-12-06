@file:OptIn(ExperimentalSansIoApi::class, InternalSocketApi::class, ExperimentalAtomicApi::class)

package com.ditchoom.socket.sansio

import com.ditchoom.sansio.Clock
import com.ditchoom.sansio.Driven
import com.ditchoom.sansio.End
import com.ditchoom.sansio.EndDetail
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.Limits
import com.ditchoom.sansio.Transport
import com.ditchoom.socket.ClientSocket
import com.ditchoom.socket.InternalSocketApi
import com.ditchoom.socket.TransportConfig
import kotlin.concurrent.atomics.AtomicInt
import kotlin.concurrent.atomics.ExperimentalAtomicApi

/**
 * A sans-io [Transport] over a connection this side accepted (one a `ServerSocket.bind()` flow emitted): its first
 * [Transport.run] pumps the session over the connection until it ends, through the same pump as a dialled one, and
 * closes it. [config] is what the server socket was allocated with; one read's room is its `io.readBufferSize`.
 *
 * ```
 * server.bind(port).collect { accepted ->
 *     launch { Session(machines, Limits.Default, Reconnect.Never).runOn(accepted.transport(config)) }
 * }
 * ```
 *
 * An accepted connection cannot be dialled again: a run after the first answers `End.Failed.Link.Unreachable` with
 * [AcceptedOnce] and touches nothing, so run its session with `Reconnect.Never`. Ends are typed as for a dialled link.
 */
@ExperimentalSansIoApi
fun ClientSocket.transport(config: TransportConfig): Transport = AcceptedTransport(this, config)

/** Why a run of an accepted connection's [Transport] after its first did not run: the connection was already used. */
@ExperimentalSansIoApi
object AcceptedOnce : EndDetail {
    override fun toString(): String = "AcceptedOnce"
}

private class AcceptedTransport(
    private val socket: ClientSocket,
    private val config: TransportConfig,
) : Transport {
    private val runs = AtomicInt(0)

    override val clock: Clock get() = MonotonicClock

    override suspend fun run(session: Driven): End<*> {
        if (!runs.compareAndSet(0, 1)) return End.Failed.Link.Unreachable(AcceptedOnce)
        return pumpSession(ByteStreamLink(socket), session, clock, Limits.Default, config.io.readBufferSize)
    }

    override fun toString(): String = "AcceptedTransport($socket)"
}
