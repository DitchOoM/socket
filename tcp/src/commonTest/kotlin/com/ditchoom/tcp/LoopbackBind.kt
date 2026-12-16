package com.ditchoom.tcp

import com.ditchoom.io.IoDsl
import com.ditchoom.leakkit.leaked
import com.ditchoom.outcome.Outcome
import com.ditchoom.transport.ClientSocket
import com.ditchoom.transport.ServerSocket
import com.ditchoom.transport.TransportConfig
import kotlinx.coroutines.flow.Flow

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

/** [ServerSocket.bind] on [LOOPBACK_V4]. */
internal suspend fun ServerSocket.bindLoopback(
    port: Int = -1,
    backlog: Int = 0,
): Flow<ClientSocket> = bind(port, LOOPBACK_V4, backlog)

/** [ServerSocket.Companion.bind] on [LOOPBACK_V4]. */
internal suspend fun ServerSocket.Companion.bindLoopback(
    port: Int,
    config: TransportConfig = TransportConfig.Default.leaked(),
    backlog: Int = 0,
): Outcome<BoundServer> = bind(port, config, LOOPBACK_V4, backlog)

/** [ServerSocket.Companion.bind]'s block form, on [LOOPBACK_V4]. */
internal suspend fun <R> ServerSocket.Companion.bindLoopback(
    port: Int,
    config: TransportConfig = TransportConfig.Default.leaked(),
    backlog: Int = 0,
    block: @IoDsl suspend BoundServer.() -> R,
): Outcome<R> = bind(port, config, LOOPBACK_V4, backlog, block)
