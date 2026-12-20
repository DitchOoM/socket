@file:OptIn(ExperimentalIoApi::class, InternalSocketApi::class)

package com.ditchoom.tcp

import com.ditchoom.address.Dial
import com.ditchoom.io.ExperimentalIoApi
import com.ditchoom.io.testkit.contract.BidiPair
import com.ditchoom.io.testkit.contract.BidiStreamContract
import com.ditchoom.io.testkit.contract.ContractFactory
import com.ditchoom.leakkit.leaked
import com.ditchoom.transport.InternalSocketApi
import com.ditchoom.transport.TransportConfig
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeout
import kotlin.test.AfterTest
import kotlin.time.Duration.Companion.seconds

/**
 * Two connected ends of one loopback TCP connection, made by this platform's own engine: [left] the dialled client, [right] the
 * accepted server side. [tls] puts TLS over it where the platform terminates TLS on a server.
 */
internal class LoopbackPairs(
    private val tls: Boolean,
) : ContractFactory<BidiPair> {
    private val made = ArrayList<TcpConnection>()

    override suspend fun create(): BidiPair {
        val transport = TransportConfig.Default.leaked().withConnectTimeout(10.seconds)
        val server =
            PlatformTcpListener.allocate(
                if (tls) TcpConfig.server(transport, testServerTls()) else TcpConfig.server(transport),
            )
        val accepted = server.bindLoopback()
        val client =
            TcpConnection.allocate(
                if (tls) TcpConfig.client(transport, TlsConfig.Insecure) else TcpConfig.client(transport),
            )
        made += client
        client.open(Dial(LOOPBACK_V4, server.port()))
        val peer = withTimeout(10.seconds) { accepted.first() }
        made += peer
        server.close()
        return BidiPair(client, peer)
    }

    /** Resets every connection this factory made: the test is over, and a reset needs no suspension. */
    fun dispose() {
        for (c in made) c.abort()
        made.clear()
    }
}

/** The BidiStream contract over this platform's TCP engine (the JVM and Android selector loop, Network.framework, Node, io_uring). */
class TcpBidiStreamContractTests : BidiStreamContract(pairs) {
    @AfterTest
    fun disposePairs() = pairs.dispose()

    private companion object {
        val pairs = LoopbackPairs(tls = false)
    }
}

/** The same contract with TLS over the connection: closeWrite sends close_notify and then the FIN. */
class TcpTlsBidiStreamContractTests : BidiStreamContract(pairs) {
    @AfterTest
    fun disposePairs() = pairs.dispose()

    private companion object {
        val pairs = LoopbackPairs(tls = true)
    }
}
