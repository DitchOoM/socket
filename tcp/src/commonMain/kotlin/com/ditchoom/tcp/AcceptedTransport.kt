@file:OptIn(ExperimentalSansIoApi::class, ExperimentalAtomicApi::class)

package com.ditchoom.tcp

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.io.drive
import com.ditchoom.outcome.Failure
import com.ditchoom.outcome.FailureKind
import com.ditchoom.outcome.ProtocolAuthor
import com.ditchoom.sansio.Clock
import com.ditchoom.sansio.Driven
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.Transport
import com.ditchoom.sansio.Watch
import com.ditchoom.tcp.sansio.onOnePumpThread
import com.ditchoom.transport.TransportConfig
import kotlin.concurrent.atomics.AtomicInt
import kotlin.concurrent.atomics.ExperimentalAtomicApi

/**
 * A sans-io [Transport] over a connection this side accepted (one a `TcpListener.bind()` flow emitted): its first
 * [Transport.run] pumps the session over the connection until it ends, through the same pump as a dialled one, and
 * closes it. [config] is what the server socket was allocated with; one read's room is its `io.readBufferSize`.
 *
 * ```kotlin skip="the machines are the protocol's own"
 * server.bind(port).collect { accepted ->
 *     launch { Session(machines, Limits.Default, Reconnect.Never).runOn(accepted.transport(config)) }
 * }
 * ```
 *
 * An accepted connection cannot be dialled again: a run after the first answers [AcceptedOnce]
 * and touches nothing, so run its session with `Reconnect.Never`. Ends are typed as for a dialled link.
 */
@ExperimentalSansIoApi
fun TcpConnection.transport(config: TransportConfig): Transport = AcceptedTransport(this, config)

/** Why a run of an accepted connection's [Transport] after its first did not run: the connection was already used. */
@OptIn(ProtocolAuthor::class)
internal object AcceptedOnce : Failure {
    override val kind: FailureKind get() = FailureKind.wrongCall

    override fun toString(): String = "Failure/Socket/AcceptedOnce"
}

private class AcceptedTransport(
    private val socket: TcpConnection,
    private val config: TransportConfig,
) : Transport,
    SendProgress {
    private val runs = AtomicInt(0)

    override val clock: Clock get() = config.clocks.monotonic

    override val memory: BufferFactory get() = config.bufferFactory

    override suspend fun run(session: Driven): Failure {
        if (!runs.compareAndSet(0, 1)) return AcceptedOnce
        return onOnePumpThread { drive(ByteStreamLink(socket), session, clock, config.sessionLimits(), config.io.readBufferSize, memory) }
    }

    override suspend fun sendProgress(): Long =
        when (val progress = socket.engine.given.progress) {
            EnginePart.No -> 0L
            is EnginePart.By -> progress.part.sendProgress()
        }

    override fun watch(): Watch = config.watch

    override fun toString(): String = "AcceptedTransport($socket)"
}
