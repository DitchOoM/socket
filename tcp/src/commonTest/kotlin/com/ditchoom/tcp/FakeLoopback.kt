@file:OptIn(InternalSocketApi::class)

package com.ditchoom.tcp

import com.ditchoom.leakkit.leaked
import com.ditchoom.outcome.Failure
import com.ditchoom.outcome.Outcome
import com.ditchoom.testkit.net.FakeNetwork
import com.ditchoom.transport.DialRoute
import com.ditchoom.transport.InternalSocketApi
import com.ditchoom.transport.TransportConfig
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.launch

/**
 * The name a test's server answers to on a [FakeNetwork]: the fake routes by the binding machine's name, not by an address, so the
 * tests that dialed the loopback address dial this instead.
 */
internal const val FAKE_SERVER = LOOPBACK_V4

/**
 * [TcpListener.Companion.bindLoopback] on this network, as the machine [FAKE_SERVER]: [port] 0 is a port the network gives. The bind
 * has finished when this returns (the network runs a machine's start to its first wait).
 */
internal fun FakeNetwork.bindLoopback(
    port: Int = 0,
    config: TransportConfig = TransportConfig.Default.leaked(),
    backlog: Int = 0,
    tls: ServerTls = ServerTls.Plaintext,
    options: TcpOptions = TcpOptions.Default,
): Outcome<TcpListener, Failure> {
    var bound: Outcome<TcpListener, Failure>? = null
    val net = this
    host(FAKE_SERVER) {
        launch { bound = TcpListener.bindLoopback(port, config, backlog, tls, options, Reach.Through(net)) }
    }
    return checkNotNull(bound) { "the fake bind did not finish" }
}

/** [PlatformTcpListener.Companion.allocate] on this network, over [config] as a connect through it would run it (its clocks, its facts). */
internal fun FakeNetwork.server(config: TransportConfig = TransportConfig.Default): PlatformTcpListener =
    allocateServer(TcpConfig.server(disclosedThrough(Reach.Through(this), config)))

/** [TcpConnection.Companion.allocate] on this network, over [config] as a connect through it would run it (its clocks, its facts). */
internal fun FakeNetwork.client(config: TransportConfig = TransportConfig.Default): TcpClientConnection =
    allocateClient(TcpConfig.client(disclosedThrough(Reach.Through(this), config)), DialRoute.OfTheSystem)

/**
 * [PlatformTcpListener.bindLoopback] of [listener] on this network, as the machine [FAKE_SERVER]; the bind has finished when
 * this returns.
 */
internal fun FakeNetwork.bindLoopback(
    listener: PlatformTcpListener,
    port: Int = 0,
    backlog: Int = 0,
): Flow<TcpConnection> {
    var bound: Flow<TcpConnection>? = null
    var failed: Throwable? = null
    host(FAKE_SERVER) {
        launch {
            try {
                bound = listener.bindLoopback(port, backlog)
            } catch (e: Throwable) {
                failed = e
            }
        }
    }
    // A bind that fails throws to its caller, as the operating system's does.
    failed?.let { throw it }
    return checkNotNull(bound) { "the fake bind did not finish" }
}
