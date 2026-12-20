@file:OptIn(InternalSocketApi::class)

package com.ditchoom.tcp

import com.ditchoom.address.Dial
import com.ditchoom.io.testkit.contract.ContractFactory
import com.ditchoom.leakkit.leaked
import com.ditchoom.outcome.orReturn
import com.ditchoom.tcp.testkit.contract.TcpTlsHalfCloseContract
import com.ditchoom.tcp.testkit.contract.TlsHalfCloseRig
import com.ditchoom.transport.InternalSocketApi
import com.ditchoom.transport.TransportConfig
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.test.AfterTest
import kotlin.time.Duration.Companion.seconds

/**
 * TLS half-close over this platform's engine, against the test TLS echo server of the platform (`startAlpnTlsServer`): a platform
 * with no TLS server to start, or whose server cannot take the case, hands the suite [TlsHalfCloseRig.Unavailable] (the skip is
 * recorded); the one platform whose client cannot put a half-close on the wire (Network.framework) says so by [tlsHalfClose].
 */
class TcpTlsHalfCloseContractTests : TcpTlsHalfCloseContract(rigs) {
    @AfterTest
    fun disposeRigs() = rigs.dispose()

    private companion object {
        val rigs = TlsEchoRigs()
    }
}

private class TlsEchoRigs : ContractFactory<TlsHalfCloseRig> {
    private val clients = ArrayList<TcpConnection>()
    private val servers = ArrayList<AlpnTlsServer>()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    override suspend fun create(): TlsHalfCloseRig {
        if (cannotStartNodeTlsServerHere(TcpTlsHalfCloseContractTests::class)) {
            return TlsHalfCloseRig.Unavailable("no TLS server can start on this host")
        }
        if (skippedOnArt(TcpTlsHalfCloseContractTests::class, ART_NO_HALF_CLOSE)) return TlsHalfCloseRig.Unavailable(ART_NO_HALF_CLOSE)
        return withContext(Dispatchers.Default) {
            val server = startAlpnTlsServer(ServerAlpn.Absent)
            servers += server
            val client =
                TcpConnection
                    .connect(
                        Dial(LOOPBACK_V4, server.port),
                        TransportConfig.Default.leaked().withConnectTimeout(10.seconds),
                        tls = TlsConfig.Insecure,
                    ).orReturn { error("no connection: $it") }
            clients += client
            TlsHalfCloseRig.Ready(client, TLS_SERVER_TRAILER, tlsHalfClose)
        }
    }

    /** Resets every client this factory made and stops its servers: the test is over. */
    fun dispose() {
        for (c in clients) c.abort()
        clients.clear()
        for (s in servers) scope.launch(start = CoroutineStart.UNDISPATCHED) { s.close() }
        servers.clear()
    }
}
