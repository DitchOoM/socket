@file:OptIn(ExperimentalSansIoApi::class, InternalSocketApi::class, ExperimentalAtomicApi::class)

package com.ditchoom.tcp

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.io.drive
import com.ditchoom.outcome.Failure
import com.ditchoom.outcome.Unavailable
import com.ditchoom.sansio.Clock
import com.ditchoom.sansio.Driven
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.Replaying
import com.ditchoom.sansio.Trace
import com.ditchoom.sansio.Transport
import com.ditchoom.transport.ClientSocket
import com.ditchoom.transport.InternalSocketApi
import com.ditchoom.transport.TransportConfig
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
 * An accepted connection cannot be dialled again: a run after the first answers [AcceptedOnce]
 * and touches nothing, so run its session with `Reconnect.Never`. Ends are typed as for a dialled link.
 */
@ExperimentalSansIoApi
fun ClientSocket.transport(config: TransportConfig): Transport = AcceptedTransport(this, config)

/** Why a run of an accepted connection's [Transport] after its first did not run: the connection was already used. */
internal object AcceptedOnce : Unavailable {
    override fun toString(): String = "Failure/Unavailable/Socket/AcceptedOnce"
}

private class AcceptedTransport(
    private val socket: ClientSocket,
    private val config: TransportConfig,
) : Transport {
    private val runs = AtomicInt(0)

    override val clock: Clock get() = config.clocks.monotonic

    override val memory: BufferFactory get() = config.bufferFactory

    override suspend fun run(session: Driven): Failure {
        if (!runs.compareAndSet(0, 1)) return AcceptedOnce
        return drive(ByteStreamLink(socket), session, clock, config.sessionLimits(), config.io.readBufferSize)
    }

    override fun trace(): Trace = config.trace

    override fun replay(): Replaying = config.replay

    override fun toString(): String = "AcceptedTransport($socket)"
}
