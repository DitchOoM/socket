@file:OptIn(com.ditchoom.http.ExperimentalHttpApi::class)

package com.ditchoom.minsdkconsumer

import com.ditchoom.address.Dial
import com.ditchoom.http.client.Bodies
import com.ditchoom.http.client.get
import com.ditchoom.http.client.httpClient
import com.ditchoom.network.NetworkMonitor
import com.ditchoom.network.open
import com.ditchoom.quic.Alpn
import com.ditchoom.quic.QuicClientOptions
import com.ditchoom.quic.connectQuic
import com.ditchoom.quic.openStream
import com.ditchoom.quic.quiche.Quiche
import com.ditchoom.tcp.ClientTls
import com.ditchoom.tcp.connectTcp
import com.ditchoom.transport.ConnectionScope
import com.ditchoom.transport.Shutdown
import com.ditchoom.transport.tls.ApplicationProtocol
import com.ditchoom.udp.bindUdp
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

/**
 * What an app calls from each module the consumer depends on: tcp, udp, quic, http and network-monitor. Never run: compiled at the
 * lowest compileSdk the published AARs allow, shrunk by R8 and linted, so a public signature that needs a newer SDK, or a consumer
 * rule that does not keep what the module needs, fails here and not in an app.
 */
fun probe(
    port: Int,
    host: String,
): String {
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    scope.launch { connectTcp(Dial(host, port), ClientTls.Plaintext) { toString() } }
    scope.launch { bindUdp { toString() } }
    scope.launch {
        connectQuic(Quiche, Dial(host, port), Alpn(ApplicationProtocol("h3")), QuicClientOptions.Default) {
            openStream { toString() }
        }
    }
    scope.launch {
        val http = ConnectionScope(CoroutineScope(SupervisorJob())).httpClient()
        http.get("http://$host:$port/", Bodies.Text)
        http.shutdown(Shutdown.Immediate)
    }
    scope.launch { NetworkMonitor.open().close() }
    return host
}
