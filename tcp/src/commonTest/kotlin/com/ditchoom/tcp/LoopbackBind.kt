package com.ditchoom.tcp

import com.ditchoom.address.LocalPort
import com.ditchoom.io.IoDsl
import com.ditchoom.leakkit.leaked
import com.ditchoom.outcome.Outcome
import com.ditchoom.transport.PlatformTcpListener
import com.ditchoom.transport.TcpConnection
import com.ditchoom.transport.TransportConfig
import kotlinx.coroutines.flow.Flow
import com.ditchoom.address.Backlog
import com.ditchoom.address.BindTo
import com.ditchoom.address.IpAddress

/**
 * The address a test's clients dial, and so the address its server binds.
 *
 * A wildcard listener (`bind()` with no host is `::`) is not the owner of its port's 127.0.0.1 half on macOS: another
 * process's 127.0.0.1-only listener can hold the same port, the kernel routes a connect to 127.0.0.1 to that more
 * specific listener, and the test's client reaches a stranger (seen as `node *:51577` beside `java 127.0.0.1:51577`).
 * A test whose clients dial loopback binds loopback, with [bindLoopback], so the bind is refused rather than shared.
 * A test that is about the wildcard or dual-stack itself says so where it binds.
 */
internal const val LOOPBACK_V4 = "127.0.0.1"

/** [PlatformTcpListener.bind] on [LOOPBACK_V4]. */
internal suspend fun PlatformTcpListener.bindLoopback(
    port: LocalPort = LocalPort.Ephemeral,
    backlog: Backlog = Backlog.OsDefault,
): Flow<TcpConnection> = bind(BindTo.at(IpAddress(LOOPBACK_V4), port), backlog)

/** The library's own ownerless bind, on [LOOPBACK_V4]. */
internal suspend fun TcpListener.Companion.bindLoopback(
    port: LocalPort,
    config: TransportConfig = TransportConfig.Default.leaked(),
    backlog: Backlog = Backlog.OsDefault,
): Outcome<TcpListener> = bind(BindTo.at(IpAddress(LOOPBACK_V4), port), config, backlog)

/** [bindTcp]'s ownerless block form, on [LOOPBACK_V4]. */
internal suspend fun <R> TcpListener.Companion.bindLoopback(
    port: LocalPort,
    config: TransportConfig = TransportConfig.Default.leaked(),
    backlog: Backlog = Backlog.OsDefault,
    block: @IoDsl suspend TcpListener.() -> R,
): Outcome<R> = bindTcp(BindTo.at(IpAddress(LOOPBACK_V4), port), config, backlog = backlog, block = block)
