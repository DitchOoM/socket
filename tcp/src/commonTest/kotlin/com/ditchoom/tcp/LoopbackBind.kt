package com.ditchoom.tcp

import com.ditchoom.address.Backlog
import com.ditchoom.address.BindTo
import com.ditchoom.address.IpAddress
import com.ditchoom.address.LocalPort
import com.ditchoom.address.Port
import com.ditchoom.io.IoDsl
import com.ditchoom.leakkit.leaked
import com.ditchoom.outcome.Failure
import com.ditchoom.outcome.Outcome
import com.ditchoom.testshared.onAPortNoSystemHandsOut
import com.ditchoom.transport.NotBound
import com.ditchoom.transport.OnThrow
import com.ditchoom.transport.TransportConfig
import kotlinx.coroutines.flow.Flow
import kotlin.test.fail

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

/** [PlatformTcpListener.bind] on [LOOPBACK_V4]: [port] 0 is a port the system gives. */
internal suspend fun PlatformTcpListener.bindLoopback(
    port: Int = 0,
    backlog: Int = 0,
): Flow<TcpConnection> = bind(loopbackAt(port), backlogOf(backlog))

/** The library's own ownerless bind, on [LOOPBACK_V4]. */
internal suspend fun TcpListener.Companion.bindLoopback(
    port: Int,
    config: TransportConfig = TransportConfig.Default.leaked(),
    backlog: Int = 0,
    tls: ServerTls = ServerTls.Plaintext,
    options: TcpOptions = TcpOptions.Default,
    reach: Reach = Reach.Os,
): Outcome<TcpListener, Failure> = bind(loopbackAt(port), tls, options, config, backlogOf(backlog), reach)

/**
 * A listener on [LOOPBACK_V4] at a port no system hands out ([onAPortNoSystemHandsOut]), for a test that gives the port up and uses its number
 * again: the system's own pick, given up, is the next outgoing connection's. A port another process holds is passed over, any other refusal
 * ends the test.
 */
internal suspend fun TcpListener.Companion.bindLoopbackWhereNoSystemHandsOut(): TcpListener =
    onAPortNoSystemHandsOut { port -> bindLoopbackUnlessHeld(port) }

/** A listener on [LOOPBACK_V4] at [port], or null when somebody holds it; any other refusal ends the test. */
internal suspend fun TcpListener.Companion.bindLoopbackUnlessHeld(port: Int): TcpListener? =
    bindLoopback(port)
        .fold({ it }, { failure -> if (failure is NotBound.PortTaken.AddressInUse) null else fail("not bound: $failure") })

/** [bindLoopback] over a [TcpConfig]. */
internal suspend fun TcpListener.Companion.bindLoopback(
    port: Int,
    config: TcpConfig,
    backlog: Int = 0,
): Outcome<TcpListener, Failure> = bind(loopbackAt(port), config, backlogOf(backlog))

/** [bindTcp]'s ownerless block form, on [LOOPBACK_V4]. */
internal suspend fun <R> TcpListener.Companion.bindLoopback(
    port: Int,
    config: TransportConfig = TransportConfig.Default.leaked(),
    backlog: Int = 0,
    tls: ServerTls = ServerTls.Plaintext,
    options: TcpOptions = TcpOptions.Default,
    reach: Reach = Reach.Os,
    block: @IoDsl suspend TcpListener.() -> R,
): Outcome<R, Failure> = bindTcp(loopbackAt(port), tls, options, config, OnThrow.Cut, backlogOf(backlog), reach, block)

/** [LOOPBACK_V4] on [port], 0 being a port the system gives. */
internal fun loopbackAt(port: Int): BindTo =
    BindTo.at(
        IpAddress(LOOPBACK_V4),
        if (port ==
            0
        ) {
            LocalPort.Ephemeral
        } else {
            LocalPort.At(Port(port))
        },
    )

internal fun backlogOf(backlog: Int): Backlog =
    if (backlog ==
        0
    ) {
        Backlog.OsDefault
    } else {
        (Backlog.AtMost.of(backlog) as Backlog.AtMost.Made.Ok).backlog
    }
