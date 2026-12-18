@file:MustUseReturnValues
@file:OptIn(InternalSocketApi::class, com.ditchoom.sansio.ExperimentalSansIoApi::class)

package com.ditchoom.tcp

import com.ditchoom.io.IoDsl
import com.ditchoom.outcome.Outcome
import com.ditchoom.outcome.orReturn
import com.ditchoom.sansio.Where
import com.ditchoom.transport.ConnectionFailure
import com.ditchoom.transport.ConnectionFailureReason
import com.ditchoom.transport.DescriptorBudget
import com.ditchoom.transport.InternalSocketApi
import com.ditchoom.transport.NotBound
import com.ditchoom.transport.TcpListener
import com.ditchoom.transport.TlsIdentityFault
import com.ditchoom.transport.TransportConfig
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext

/**
 * Binds a TCP server on [host]:[port] (every address when [host] is null; port 0 takes an ephemeral port, read
 * [BoundServer.port]) and answers it, the caller's to [close][BoundServer.close]; or why nothing is bound, [NotBound].
 * [config] applies to every accepted connection; with [TransportConfig.withServerTls] each completes a TLS handshake first, and
 * a platform that cannot answers [NotBound] with [ConnectionFailureReason.TlsIdentityUnusable].
 *
 * ```
 * val server = TcpListener.bind(0).orReturn { return it }
 * ```
 */
suspend fun TcpListener.Companion.bind(
    port: Int,
    config: TransportConfig = TransportConfig.Default,
    host: String? = null,
    backlog: Int = 0,
): Outcome<BoundServer> = bindOn(DescriptorBudget.Process, port, config, host, backlog)

/**
 * [bind] reporting to [budget]. Only a server of the operating system holds a descriptor, so only it reports: a server of
 * a test's [com.ditchoom.transport.SocketNetwork] binds at once, with no hop to the blocking dispatcher a budget's first
 * report makes, which a test's virtual time does not drive.
 */
internal suspend fun bindOn(
    budget: DescriptorBudget,
    port: Int,
    config: TransportConfig,
    host: String? = null,
    backlog: Int = 0,
): Outcome<BoundServer> {
    val server = config.allocateServer()
    if (config.serverTls != null && server !is TlsTerminatingServer) {
        withContext(NonCancellable) { server.close() }
        return Outcome.failed(NotBound(port, ConnectionFailureReason.TlsIdentityUnusable(TlsIdentityFault.ServerTlsUnsupported)))
    }
    val accepted =
        try {
            server.bind(port, host, backlog)
        } catch (e: CancellationException) {
            withContext(NonCancellable) { server.close() }
            throw e
        } catch (e: Throwable) {
            withContext(NonCancellable) { server.close() }
            return Outcome.failed(NotBound(port, (e as? ConnectionFailure)?.reason ?: ConnectionFailureReason.Unknown(e.toString())))
        }
    if (config.reach === TransportConfig.Reach.Os) budget.onServerBind(config.descriptorLimit, config.watch, Where.Server(server.port()))
    return Outcome.ok(SocketServer(server, accepted, config.watch, config.slowStep))
}

/**
 * [bind], then [block] with the server as its receiver; the server unbinds when [block] returns, throws or is cancelled.
 * Answers [block]'s value, or why nothing was bound.
 *
 * ```
 * TcpListener.bind(7000) {
 *     serve { receiveEach(LineCodec) { line -> send(line.uppercase(), LineCodec) } }
 * }.orReturn { why -> return log(why) }
 * ```
 */
suspend fun <R> TcpListener.Companion.bind(
    port: Int,
    config: TransportConfig = TransportConfig.Default,
    host: String? = null,
    backlog: Int = 0,
    block: @IoDsl suspend BoundServer.() -> R,
): Outcome<R> {
    val server = bind(port, config, host, backlog).orReturn { return Outcome.failed(it) }
    return try {
        Outcome.ok(server.block())
    } finally {
        withContext(NonCancellable) { server.close() }
    }
}
