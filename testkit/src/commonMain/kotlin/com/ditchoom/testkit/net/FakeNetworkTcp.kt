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
    config: TransportConfig = TransportConfig.Default,
    onThrow: OnThrow = OnThrow.Cut,
    tls: ClientTls = ClientTls.Plaintext,
    options: TcpOptions = TcpOptions.Default,
    block: @IoDsl suspend TcpConnection.() -> R,
): Outcome<R, NotOpened> = connectTcp(to, config, onThrow, tls, options, Reach.Through(this), block)

/** [connectTcp] on this network, held by [owner]. */
suspend fun FakeNetwork.connectTcp(
    owner: ConnectionScope,
    to: Dial,
    config: TransportConfig = owner.config,
    onThrow: OnThrow = owner.onThrow,
    tls: ClientTls = ClientTls.Plaintext,
    options: TcpOptions = TcpOptions.Default,
): Outcome<TcpConnection, NotOpened> = owner.connectTcp(to, config, onThrow, tls, options, Reach.Through(this))

/** [connectTcp] on this network, held by [owner], then [block] on the connection. */
suspend fun <R> FakeNetwork.connectTcp(
    owner: ConnectionScope,
    to: Dial,
    config: TransportConfig = owner.config,
    onThrow: OnThrow = owner.onThrow,
    tls: ClientTls = ClientTls.Plaintext,
    options: TcpOptions = TcpOptions.Default,
    block: @IoDsl suspend TcpConnection.() -> R,
): Outcome<R, NotOpened> = owner.connectTcp(to, config, onThrow, tls, options, Reach.Through(this), block)

/** [bindTcp] on this network, with an owner of its own for [block]. */
suspend fun <R> FakeNetwork.bindTcp(
    at: BindTo,
    config: TransportConfig = TransportConfig.Default,
    backlog: Backlog = Backlog.OsDefault,
    onThrow: OnThrow = OnThrow.Cut,
    tls: ServerTls = ServerTls.Plaintext,
    options: TcpOptions = TcpOptions.Default,
    block: @IoDsl suspend TcpListener.() -> R,
): Outcome<R, NotBound> = bindTcp(at, config, backlog, onThrow, tls, options, Reach.Through(this), block)

/** [bindTcp] on this network, held by [owner]. */
suspend fun FakeNetwork.bindTcp(
    owner: ConnectionScope,
    at: BindTo,
    config: TransportConfig = owner.config,
    backlog: Backlog = Backlog.OsDefault,
    onThrow: OnThrow = owner.onThrow,
    tls: ServerTls = ServerTls.Plaintext,
    options: TcpOptions = TcpOptions.Default,
): Outcome<TcpListener, NotBound> = owner.bindTcp(at, config, backlog, onThrow, tls, options, Reach.Through(this))

/** [bindTcp] on this network, held by [owner], then [block] on the server. */
suspend fun <R> FakeNetwork.bindTcp(
    owner: ConnectionScope,
    at: BindTo,
    config: TransportConfig = owner.config,
    backlog: Backlog = Backlog.OsDefault,
    onThrow: OnThrow = owner.onThrow,
    tls: ServerTls = ServerTls.Plaintext,
    options: TcpOptions = TcpOptions.Default,
    block: @IoDsl suspend TcpListener.() -> R,
): Outcome<R, NotBound> = owner.bindTcp(at, config, backlog, onThrow, tls, options, Reach.Through(this), block)

/** [TcpConnection.connect] on this network. */
suspend fun FakeNetwork.connect(
    to: Dial,
    config: TransportConfig = TransportConfig.Default,
    tls: ClientTls = ClientTls.Plaintext,
    options: TcpOptions = TcpOptions.Default,
): Outcome<TcpConnection, NotOpened> = TcpConnection.connect(to, config, tls, options, Reach.Through(this))

/** [TcpListener.bind] on this network. */
suspend fun FakeNetwork.bind(
    at: BindTo,
    config: TransportConfig = TransportConfig.Default,
    backlog: Backlog = Backlog.OsDefault,
    tls: ServerTls = ServerTls.Plaintext,
    options: TcpOptions = TcpOptions.Default,
): Outcome<TcpListener, NotBound> = TcpListener.bind(at, config, backlog, tls, options, Reach.Through(this))

/** [TcpConnection.transport] on this network. */
fun FakeNetwork.transport(
    to: Dial,
    config: TransportConfig,
    tls: ClientTls = ClientTls.Plaintext,
    options: TcpOptions = TcpOptions.Default,
): Transport = TcpConnection.transport(to, config, tls, options, Reach.Through(this))
