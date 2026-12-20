@file:OptIn(ExperimentalIoApi::class, InternalSocketApi::class)

package com.ditchoom.tcp

import com.ditchoom.address.Dial
import com.ditchoom.io.Deadline
import com.ditchoom.io.ExperimentalIoApi
import com.ditchoom.io.testkit.contract.ContractFactory
import com.ditchoom.leakkit.leaked
import com.ditchoom.tcp.testkit.contract.TcpBidiStreamContract
import com.ditchoom.tcp.testkit.contract.TcpPair
import com.ditchoom.transport.InternalSocketApi
import com.ditchoom.transport.TransportConfig
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.test.AfterTest
import kotlin.time.Duration.Companion.seconds

/**
 * Two connected ends of one loopback TCP connection, made by this platform's own engine: [left] the dialled client, [right] the
 * accepted server side. [tls] puts TLS over it where the platform terminates TLS on a server.
 */
internal class LoopbackPairs(
    private val tls: Boolean,
) : ContractFactory<TcpPair> {
    private val made = ArrayList<TcpConnection>()
    private val servers = ArrayList<PlatformTcpListener>()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val serving = ArrayList<Job>()

    // Made on real time: the contract runs under `runTest`, whose virtual clock runs a dial's connect timeout out while the
    // platform's callback is still on its way, and a timeout is an engine's, not what the contract is about.
    override suspend fun create(): TcpPair = withContext(Dispatchers.Default) { open() }

    private suspend fun open(): TcpPair {
        // No read or write bound: the contract runs under `runTest`, whose virtual clock would end a bounded wait the moment the
        // platform's own event is still on its way, and no timeout is what the contract is about.
        val transport =
            TransportConfig.Default
                .leaked()
                .withConnectTimeout(10.seconds)
                .withReadPolicy(Deadline.UntilClosed)
                .withWritePolicy(Deadline.UntilClosed)
        val server =
            PlatformTcpListener.allocate(
                if (tls) TcpConfig.server(transport, testServerTls()) else TcpConfig.server(transport),
            )
        val accepted = server.bindLoopback()
        // Collected from the start: a TLS server shakes hands inside its accept loop, so the client's open needs it running.
        val arrivals = Channel<TcpConnection>(Channel.UNLIMITED)
        serving.add(scope.launch { accepted.collect { arrivals.send(it) } })
        val client =
            TcpConnection.allocate(
                if (tls) TcpConfig.client(transport, TlsConfig.Insecure) else TcpConfig.client(transport),
            )
        made += client
        client.open(Dial(LOOPBACK_V4, server.port()))
        val peer = arrivals.receive()
        made += peer
        servers += server
        return TcpPair(client, peer)
    }

    /** Resets every connection this factory made and stops its servers: the test is over. */
    fun dispose() {
        for (c in made) c.abort()
        made.clear()
        for (j in serving) j.cancel()
        serving.clear()
        // The listener's close suspends, so it runs on the scope, UNDISPATCHED: it has begun (and is counted as a close that began) before
        // this returns, so the next test's wait for closes cannot find a listener whose close had not started.
        for (s in servers) scope.launch(start = CoroutineStart.UNDISPATCHED) { s.close() }
        servers.clear()
    }
}

/** The TCP BidiStream contract (the io BidiStream cases and the TCP cases) over this platform's TCP engine (the JVM and Android selector loop, Network.framework, Node, io_uring). */
class TcpBidiStreamContractTests : TcpBidiStreamContract(pairs) {
    @AfterTest
    fun disposePairs() = pairs.dispose()

    private companion object {
        val pairs = LoopbackPairs(tls = false)
    }
}
