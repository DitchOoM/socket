@file:MustUseReturnValues
@file:OptIn(InternalSocketApi::class, com.ditchoom.sansio.ExperimentalSansIoApi::class)

package com.ditchoom.testkit.net

import com.ditchoom.address.Backlog
import com.ditchoom.address.BindTo
import com.ditchoom.address.Dial
import com.ditchoom.io.IoDsl
import com.ditchoom.outcome.Outcome
import com.ditchoom.sansio.Transport
import com.ditchoom.tcp.ClientTls
import com.ditchoom.tcp.Reach
import com.ditchoom.tcp.ServerTls
import com.ditchoom.tcp.TcpConnection
import com.ditchoom.tcp.TcpListener
import com.ditchoom.tcp.TcpOptions
import com.ditchoom.tcp.bind
import com.ditchoom.tcp.bindTcp
import com.ditchoom.tcp.connect
import com.ditchoom.tcp.connectTcp
import com.ditchoom.tcp.transport
import com.ditchoom.transport.ConnectionScope
import com.ditchoom.transport.InternalSocketApi
import com.ditchoom.transport.NotBound
import com.ditchoom.transport.NotOpened
import com.ditchoom.transport.OnThrow
import com.ditchoom.transport.TransportConfig

// The TCP verbs of `:tcp` with their sockets from a FakeNetwork. The public verbs always use the operating system's sockets;
// these are how a test puts the app's own connects and binds on the fake network instead.

/** [connectTcp] on this network, with no owner to name. */
suspend fun <R> FakeNetwork.connectTcp(
    to: Dial,
    tls: ClientTls,
    options: TcpOptions = TcpOptions.Default,
    config: TransportConfig = TransportConfig.Default,
    onThrow: OnThrow = OnThrow.Cut,
    block: @IoDsl suspend TcpConnection.() -> R,
): Outcome<R, NotOpened> = connectTcp(to, tls, options, config, onThrow, Reach.Through(this), block)

/** [connectTcp] on this network, held by [owner]. */
suspend fun FakeNetwork.connectTcp(
    owner: ConnectionScope,
    to: Dial,
    tls: ClientTls,
    options: TcpOptions = TcpOptions.Default,
    config: TransportConfig = owner.config,
    onThrow: OnThrow = owner.onThrow,
): Outcome<TcpConnection, NotOpened> = owner.connectTcp(to, tls, options, config, onThrow, Reach.Through(this))

/** [connectTcp] on this network, held by [owner], then [block] on the connection. */
suspend fun <R> FakeNetwork.connectTcp(
    owner: ConnectionScope,
    to: Dial,
    tls: ClientTls,
    options: TcpOptions = TcpOptions.Default,
    config: TransportConfig = owner.config,
    onThrow: OnThrow = owner.onThrow,
    block: @IoDsl suspend TcpConnection.() -> R,
): Outcome<R, NotOpened> = owner.connectTcp(to, tls, options, config, onThrow, Reach.Through(this), block)

/** [bindTcp] on this network, with an owner of its own for [block]. */
suspend fun <R> FakeNetwork.bindTcp(
    at: BindTo,
    tls: ServerTls,
    options: TcpOptions = TcpOptions.Default,
    config: TransportConfig = TransportConfig.Default,
    onThrow: OnThrow = OnThrow.Cut,
    backlog: Backlog = Backlog.OsDefault,
    block: @IoDsl suspend TcpListener.() -> R,
): Outcome<R, NotBound> = bindTcp(at, tls, options, config, onThrow, backlog, Reach.Through(this), block)

/** [bindTcp] on this network, held by [owner]. */
suspend fun FakeNetwork.bindTcp(
    owner: ConnectionScope,
    at: BindTo,
    tls: ServerTls,
    options: TcpOptions = TcpOptions.Default,
    config: TransportConfig = owner.config,
    onThrow: OnThrow = owner.onThrow,
    backlog: Backlog = Backlog.OsDefault,
): Outcome<TcpListener, NotBound> = owner.bindTcp(at, tls, options, config, onThrow, backlog, Reach.Through(this))

/** [bindTcp] on this network, held by [owner], then [block] on the server. */
suspend fun <R> FakeNetwork.bindTcp(
    owner: ConnectionScope,
    at: BindTo,
    tls: ServerTls,
    options: TcpOptions = TcpOptions.Default,
    config: TransportConfig = owner.config,
    onThrow: OnThrow = owner.onThrow,
    backlog: Backlog = Backlog.OsDefault,
    block: @IoDsl suspend TcpListener.() -> R,
): Outcome<R, NotBound> = owner.bindTcp(at, tls, options, config, onThrow, backlog, Reach.Through(this), block)

/** [TcpConnection.connect] on this network. */
suspend fun FakeNetwork.connect(
    to: Dial,
    tls: ClientTls,
    options: TcpOptions = TcpOptions.Default,
    config: TransportConfig = TransportConfig.Default,
): Outcome<TcpConnection, NotOpened> = TcpConnection.connect(to, tls, options, config, Reach.Through(this))

/** [TcpListener.bind] on this network. */
suspend fun FakeNetwork.bind(
    at: BindTo,
    tls: ServerTls,
    options: TcpOptions = TcpOptions.Default,
    config: TransportConfig = TransportConfig.Default,
    backlog: Backlog = Backlog.OsDefault,
): Outcome<TcpListener, NotBound> = TcpListener.bind(at, tls, options, config, backlog, Reach.Through(this))

/** [TcpConnection.transport] on this network. */
fun FakeNetwork.transport(
    to: Dial,
    tls: ClientTls,
    options: TcpOptions = TcpOptions.Default,
    config: TransportConfig,
): Transport = TcpConnection.transport(to, tls, options, config, Reach.Through(this))
