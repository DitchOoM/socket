@file:MustUseReturnValues
@file:OptIn(InternalSocketApi::class, ExperimentalSansIoApi::class)

package com.ditchoom.tcp

import com.ditchoom.address.Backlog
import com.ditchoom.address.BindTo
import com.ditchoom.address.Dial
import com.ditchoom.io.IoDsl
import com.ditchoom.outcome.Outcome
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.Transport
import com.ditchoom.transport.ConnectionScope
import com.ditchoom.transport.InternalSocketApi
import com.ditchoom.transport.NotBound
import com.ditchoom.transport.NotOpened
import com.ditchoom.transport.OnThrow
import com.ditchoom.transport.TransportConfig

// The client verbs of `:tcp` with their sockets from a RecordingNetwork: how an app's own connects are recorded.

/** [connectTcp] on this network, with no owner to name. */
public suspend fun <R> RecordingNetwork.connectTcp(
    to: Dial,
    config: TransportConfig = TransportConfig.Default,
    onThrow: OnThrow = OnThrow.Cut,
    tls: ClientTls = ClientTls.Plaintext,
    options: TcpOptions = TcpOptions.Default,
    block: @IoDsl suspend TcpConnection.() -> R,
): Outcome<R, NotOpened> = connectTcp(to, config, onThrow, tls, options, Reach.Through(this), block)

/** [connectTcp] on this network, held by [owner]. */
public suspend fun RecordingNetwork.connectTcp(
    owner: ConnectionScope,
    to: Dial,
    config: TransportConfig = owner.config,
    onThrow: OnThrow = owner.onThrow,
    tls: ClientTls = ClientTls.Plaintext,
    options: TcpOptions = TcpOptions.Default,
): Outcome<TcpConnection, NotOpened> = owner.connectTcp(to, config, onThrow, tls, options, Reach.Through(this))

/** [TcpConnection.connect] on this network. */
public suspend fun RecordingNetwork.connect(
    to: Dial,
    config: TransportConfig = TransportConfig.Default,
    tls: ClientTls = ClientTls.Plaintext,
    options: TcpOptions = TcpOptions.Default,
): Outcome<TcpConnection, NotOpened> = TcpConnection.connect(to, config, tls, options, Reach.Through(this))

/** [TcpConnection.transport] on this network: what an app's client (HTTP, MQTT, WebSocket) is built on to have its connections recorded. */
public fun RecordingNetwork.transport(
    to: Dial,
    config: TransportConfig,
    tls: ClientTls = ClientTls.Plaintext,
    options: TcpOptions = TcpOptions.Default,
): Transport = TcpConnection.transport(to, config, tls, options, Reach.Through(this))

// The server verbs of `:tcp` with their listener from a RecordingNetwork: each connection the server accepts is recorded too.

/** [bindTcp] on this network, with an owner of its own for [block]: the connections [block]'s server accepts are told to the recording. */
public suspend fun <R> RecordingNetwork.bindTcp(
    at: BindTo,
    config: TransportConfig = TransportConfig.Default,
    backlog: Backlog = Backlog.OsDefault,
    onThrow: OnThrow = OnThrow.Cut,
    tls: ServerTls = ServerTls.Plaintext,
    options: TcpOptions = TcpOptions.Default,
    block: @IoDsl suspend TcpListener.() -> R,
): Outcome<R, NotBound> = bindTcp(at, config, backlog, onThrow, tls, options, Reach.Through(this), block)

/** [TcpListener.bind] on this network: the connections the server accepts are told to the recording. */
public suspend fun RecordingNetwork.bind(
    at: BindTo,
    config: TransportConfig = TransportConfig.Default,
    backlog: Backlog = Backlog.OsDefault,
    tls: ServerTls = ServerTls.Plaintext,
    options: TcpOptions = TcpOptions.Default,
): Outcome<TcpListener, NotBound> = TcpListener.bind(at, config, backlog, tls, options, Reach.Through(this))
