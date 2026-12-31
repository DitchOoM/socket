@file:MustUseReturnValues
@file:OptIn(InternalSocketApi::class, ExperimentalContracts::class)

package com.ditchoom.tcp

import com.ditchoom.address.Backlog
import com.ditchoom.address.BindTo
import com.ditchoom.address.Dial
import com.ditchoom.io.IoDsl
import com.ditchoom.outcome.Outcome
import com.ditchoom.transport.ConnectionScope
import com.ditchoom.transport.DescriptorBudget
import com.ditchoom.transport.InternalSocketApi
import com.ditchoom.transport.NotBound
import com.ditchoom.transport.NotOpened
import com.ditchoom.transport.OnThrow
import com.ditchoom.transport.TransportConfig
import com.ditchoom.transport.connectionScope
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import kotlin.contracts.ExperimentalContracts
import kotlin.contracts.InvocationKind
import kotlin.contracts.contract

// The opens of TcpOpen.kt with the one extra input the public forms hide: where the sockets come from ([Reach]). They are the
// only way in for `:testkit`'s `FakeNetwork`; the public forms delegate here with [Reach.Os].

/** [connectTcp] with its sockets from [reach]. */
@InternalSocketApi
suspend fun ConnectionScope.connectTcp(
    to: Dial,
    tls: ClientTls,
    options: TcpOptions,
    config: TransportConfig,
    onThrow: OnThrow,
    reach: Reach,
): Outcome<TcpConnection, NotOpened> {
    // Before anything is dialled: no name is resolved, no socket opened, no interceptor asked.
    refusal()?.let { return Outcome.failed(it) }
    return TcpConnection
        .connect(to, tls, options, config, reach)
        .fold({ connection -> holding(connection, onThrow) }, { Outcome.failed(it) })
}

/** [connectTcp] with its sockets from [reach], then [block] on the connection. */
@InternalSocketApi
suspend fun <R> ConnectionScope.connectTcp(
    to: Dial,
    tls: ClientTls,
    options: TcpOptions,
    config: TransportConfig,
    onThrow: OnThrow,
    reach: Reach,
    block: @IoDsl suspend TcpConnection.() -> R,
): Outcome<R, NotOpened> {
    contract { callsInPlace(block, InvocationKind.AT_MOST_ONCE) }
    return connectTcp(to, tls, options, config, onThrow, reach).fold({ connection -> Outcome.ok(connection.ran(block)) }, {
        Outcome.failed(it)
    })
}

/** [connectTcp] with no owner to name, its sockets from [reach]. */
@InternalSocketApi
suspend fun <R> connectTcp(
    to: Dial,
    tls: ClientTls,
    options: TcpOptions,
    config: TransportConfig,
    onThrow: OnThrow,
    reach: Reach,
    block: @IoDsl suspend TcpConnection.() -> R,
): Outcome<R, NotOpened> {
    contract { callsInPlace(block, InvocationKind.AT_MOST_ONCE) }
    return standalone.connectTcp(to, tls, options, config, onThrow, reach, block)
}

/** [bindTcp] with its sockets from [reach]. */
@InternalSocketApi
suspend fun ConnectionScope.bindTcp(
    at: BindTo,
    tls: ServerTls,
    options: TcpOptions,
    config: TransportConfig,
    onThrow: OnThrow,
    backlog: Backlog,
    reach: Reach,
): Outcome<TcpListener, NotBound> =
    bindOn(
        DescriptorBudget.Process,
        at,
        TcpConfig.server(disclosedThrough(reach, config), tls, options),
        reach,
        backlog,
        onThrow,
    )

/** [bindTcp] with its sockets from [reach], then [block] on the server. */
@InternalSocketApi
suspend fun <R> ConnectionScope.bindTcp(
    at: BindTo,
    tls: ServerTls,
    options: TcpOptions,
    config: TransportConfig,
    onThrow: OnThrow,
    backlog: Backlog,
    reach: Reach,
    block: @IoDsl suspend TcpListener.() -> R,
): Outcome<R, NotBound> {
    contract { callsInPlace(block, InvocationKind.AT_MOST_ONCE) }
    return bindTcp(at, tls, options, config, onThrow, backlog, reach).fold(
        { server ->
            try {
                Outcome.ok(server.block())
            } finally {
                withContext(NonCancellable) { server.stopAccepting() }
            }
        },
        { Outcome.failed(it) },
    )
}

/** [bindTcp] with an owner of its own for [block], its sockets from [reach]. */
@InternalSocketApi
suspend fun <R> bindTcp(
    at: BindTo,
    tls: ServerTls,
    options: TcpOptions,
    config: TransportConfig,
    onThrow: OnThrow,
    backlog: Backlog,
    reach: Reach,
    block: @IoDsl suspend TcpListener.() -> R,
): Outcome<R, NotBound> {
    contract { callsInPlace(block, InvocationKind.AT_MOST_ONCE) }
    return connectionScope(config, onThrow) { bindTcp(at, tls, options, config, onThrow, backlog, reach, block) }
}
