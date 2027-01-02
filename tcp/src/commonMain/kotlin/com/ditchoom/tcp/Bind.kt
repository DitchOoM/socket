@file:MustUseReturnValues
@file:OptIn(com.ditchoom.sansio.ExperimentalSansIoApi::class)

package com.ditchoom.tcp

import com.ditchoom.address.Backlog
import com.ditchoom.address.BindTo
import com.ditchoom.outcome.Outcome
import com.ditchoom.sansio.Where
import com.ditchoom.transport.ConnectionScope
import com.ditchoom.transport.DescriptorBudget
import com.ditchoom.transport.InternalSocketApi
import com.ditchoom.transport.IoFault
import com.ditchoom.transport.NotBound
import com.ditchoom.transport.OnThrow
import com.ditchoom.transport.PlatformCode
import com.ditchoom.transport.PlatformDetail
import com.ditchoom.transport.SocketOperation
import com.ditchoom.transport.TlsIdentityFault
import com.ditchoom.transport.TransportConfig
import com.ditchoom.transport.TransportException
import com.ditchoom.transport.TransportFailure
import com.ditchoom.transport.mayBind
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.withContext

/** The owner of what the library's own plain forms open ([TcpListener.Companion.bind]): nothing ends it, so nothing is left open on it. */
internal val standalone: ConnectionScope by lazy { ConnectionScope(CoroutineScope(SupervisorJob())) }

/**
 * Binds a TCP server at [at] with no owner of the caller's, for the library's own tests and pools: the server belongs to
 * a standalone owner nothing ends, so stop it with [TcpListener.stopAccepting]. An app binds with [bindTcp].
 */
@InternalSocketApi
suspend fun TcpListener.Companion.bind(
    at: BindTo,
    tls: ServerTls,
    options: TcpOptions = TcpOptions.Default,
    config: TransportConfig = TransportConfig.Default,
    backlog: Backlog = Backlog.OsDefault,
): Outcome<TcpListener, NotBound> = bind(at, tls, options, config, backlog, Reach.Os)

/** [bind] with its server from [reach]: the operating system's, or a test's network. */
@InternalSocketApi
suspend fun TcpListener.Companion.bind(
    at: BindTo,
    tls: ServerTls,
    options: TcpOptions,
    config: TransportConfig,
    backlog: Backlog,
    reach: Reach,
): Outcome<TcpListener, NotBound> =
    bindOn(DescriptorBudget.Process, at, TcpConfig.server(disclosedThrough(reach, config), tls, options), reach, backlog)

/**
 * [bind] reporting to [budget]. Only a server of the operating system holds a descriptor, so only it reports: a server of
 * a test's [SocketNetwork] binds at once, with no hop to the blocking dispatcher a budget's first
 * report makes, which a test's virtual time does not drive.
 */
internal suspend fun bindOn(
    budget: DescriptorBudget,
    at: BindTo,
    config: TcpConfig,
    reach: Reach,
    backlog: Backlog = Backlog.OsDefault,
): Outcome<TcpListener, NotBound> = standalone.bindOn(budget, at, config, reach, backlog, standalone.onThrow)

/** [bindOn] with this owner holding the server: it stops accepting when the owner ends. */
internal suspend fun ConnectionScope.bindOn(
    budget: DescriptorBudget,
    at: BindTo,
    config: TcpConfig,
    reach: Reach,
    backlog: Backlog,
    onThrow: OnThrow,
): Outcome<TcpListener, NotBound> {
    refusal()?.let { return Outcome.failed(it) }
    config.transport.mayBind(at).fold({ }, { return Outcome.failed(it) })
    val server =
        try {
            config.allocateServer(reach)
        } catch (e: TransportException) {
            // A platform without sockets makes no listener that could be bound.
            return Outcome.failed(NotBound(at, e.failure))
        }
    if (config.serverTls != null && server !is TlsTerminatingServer) {
        withContext(NonCancellable) { server.close() }
        return Outcome.failed(NotBound(at, TransportFailure.Tls.IdentityUnusable(TlsIdentityFault.ServerTlsUnsupported)))
    }
    val accepted =
        try {
            server.bind(at, backlog).also {
                if (reach === Reach.Os) budget.onServerBind(config.descriptorLimit, config.watch, Where.Server(server.port().number))
            }
        } catch (e: CancellationException) {
            withContext(NonCancellable) { server.close() }
            throw e
        } catch (e: Throwable) {
            withContext(NonCancellable) { server.close() }
            return Outcome.failed(
                NotBound(
                    at,
                    (e as? TransportException)?.failure
                        ?: IoFault.Unmapped(
                            SocketOperation.Listen,
                            PlatformCode.Jdk(e::class.simpleName ?: "Throwable"),
                            PlatformDetail.Text(e.toString()),
                        ),
                ),
            )
        }
    val listener =
        SocketServer(
            server,
            accepted.map { engine ->
                engine.asConnection()
            },
            this,
            onThrow,
            config.watch,
            config.slowStep,
            config.transport.workers,
        )
    val place = admit(listener)
    if (place == null) {
        // The owner began to end while the socket was being bound: nothing is served on it.
        refuse(listener)
        return Outcome.failed(refusal() ?: com.ditchoom.transport.ScopeEnded(com.ditchoom.sansio.ScopeEnd.ShutdownCalled))
    }
    listener.placed(place)
    return Outcome.ok(listener)
}
