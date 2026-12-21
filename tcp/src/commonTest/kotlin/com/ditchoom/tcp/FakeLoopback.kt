@file:OptIn(InternalSocketApi::class)

package com.ditchoom.tcp

import com.ditchoom.leakkit.leaked
import com.ditchoom.outcome.Outcome
import com.ditchoom.testkit.net.FakeNetwork
import com.ditchoom.transport.InternalSocketApi
import com.ditchoom.transport.TransportConfig
import kotlinx.coroutines.launch

/**
 * The name a test's server answers to on a [FakeNetwork]: the fake routes by the binding machine's name, not by an address, so the
 * tests that dialed the loopback address dial this instead.
 */
internal const val FAKE_SERVER = "server.test"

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
): Outcome<TcpListener> {
    var bound: Outcome<TcpListener>? = null
    val net = this
    host(FAKE_SERVER) {
        launch { bound = TcpListener.bindLoopback(port, config, backlog, tls, options, Reach.Through(net)) }
    }
    return checkNotNull(bound) { "the fake bind did not finish" }
}
