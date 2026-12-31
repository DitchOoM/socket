package com.ditchoom.tcp

import com.ditchoom.address.Backlog
import com.ditchoom.address.BindTo
import com.ditchoom.address.Dial
import com.ditchoom.io.IoDsl
import com.ditchoom.outcome.Failure
import com.ditchoom.outcome.Outcome
import com.ditchoom.transport.OnThrow

/*
 * The verbs over a TcpConfig, for the tests that build their settings once (a TcpConfig holds the transport config, the TLS and
 * the options) and hand them to several calls. Production code passes the three as the typed arguments of connectTcp / bindTcp.
 */

internal suspend fun TcpConnection.Companion.connect(
    to: Dial,
    config: TcpConfig,
    reach: Reach = Reach.Os,
): Outcome<TcpConnection, Failure> = connect(to, config.tlsMode, config.options, config.transport, reach)

internal suspend fun <R> connectTcp(
    to: Dial,
    config: TcpConfig,
    onThrow: OnThrow = OnThrow.Cut,
    reach: Reach = Reach.Os,
    block: @IoDsl suspend TcpConnection.() -> R,
): Outcome<R, Failure> = connectTcp(to, config.tlsMode, config.options, config.transport, onThrow, reach, block)

internal suspend fun TcpListener.Companion.bind(
    at: BindTo,
    config: TcpConfig,
    backlog: Backlog = Backlog.OsDefault,
    reach: Reach = Reach.Os,
): Outcome<TcpListener, Failure> = bind(at, config.serverTlsMode, config.options, config.transport, backlog, reach)

internal suspend fun <R> bindTcp(
    at: BindTo,
    config: TcpConfig,
    backlog: Backlog = Backlog.OsDefault,
    onThrow: OnThrow = OnThrow.Cut,
    reach: Reach = Reach.Os,
    block: @IoDsl suspend TcpListener.() -> R,
): Outcome<R, Failure> = bindTcp(at, config.serverTlsMode, config.options, config.transport, onThrow, backlog, reach, block)
