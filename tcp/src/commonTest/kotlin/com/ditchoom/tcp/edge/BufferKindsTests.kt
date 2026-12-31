@file:OptIn(InternalSocketApi::class, ExperimentalCoroutinesApi::class)

package com.ditchoom.tcp.edge

import com.ditchoom.address.BindTo
import com.ditchoom.address.Dial
import com.ditchoom.address.Port
import com.ditchoom.buffer.BufferFactory
import com.ditchoom.io.testkit.contract.BufferKindsContract
import com.ditchoom.io.testkit.contract.ContractFactory
import com.ditchoom.io.testkit.contract.map
import com.ditchoom.tcp.ClientTls
import com.ditchoom.tcp.LoopbackPairs
import com.ditchoom.tcp.ServerTls
import com.ditchoom.tcp.TcpConnection
import com.ditchoom.tcp.testkit.contract.TcpPair
import com.ditchoom.testkit.net.FakeNetwork
import com.ditchoom.testkit.net.bind
import com.ditchoom.testkit.net.connect
import com.ditchoom.transport.InternalSocketApi
import com.ditchoom.transport.TransportConfig
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestCoroutineScheduler
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.withContext

/** This platform's TCP engine carries any buffer, on whatever memory it is given. */
class TcpBufferKindsTests :
    BufferKindsContract({ LoopbackPairs(tls = false, TransportConfig.Default.withBufferFactory(it)).map { pair -> pair.bidi() } })

/** The fake network's connections are the library's own over a link in memory: held to the same. */
class FakeNetworkBufferKindsTests : BufferKindsContract({ FakePairs(it).map { pair -> pair.bidi() } })

/** Two connected ends on a [FakeNetwork], which runs on the scheduler of the test that asks. */
internal class FakePairs(
    private val memory: BufferFactory,
) : ContractFactory<TcpPair> {
    private val made = ArrayList<TcpConnection>()

    override suspend fun create(): TcpPair {
        val scheduler = checkNotNull(currentCoroutineContext()[TestCoroutineScheduler]) { "not in a test" }
        return withContext(StandardTestDispatcher(scheduler)) {
            val net = FakeNetwork(TestScope(scheduler))
            val config = TransportConfig.Default.withBufferFactory(memory)
            val arrivals = Channel<TcpConnection>(Channel.UNLIMITED)
            net.host("server.test") {
                launch {
                    net.bind(BindTo.anyAddress(Port(7000)), ServerTls.Plaintext, config = config).fold({ listener ->
                        listener.serve {
                            arrivals.send(this)
                            awaitCancellation()
                        }
                    }, { error("not bound: $it") })
                }
            }
            val client =
                net
                    .connect(
                        Dial("server.test", 7000),
                        ClientTls.Plaintext,
                        config = config,
                    ).fold({ it }, { error("not connected: $it") })
            val server = arrivals.receive()
            made += listOf(client, server)
            TcpPair(client, server)
        }
    }

    override suspend fun dispose() {
        for (connection in made) connection.close()
    }
}
