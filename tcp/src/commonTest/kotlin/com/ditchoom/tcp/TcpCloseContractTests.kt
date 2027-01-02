@file:OptIn(InternalSocketApi::class)

package com.ditchoom.tcp

import com.ditchoom.address.BindTo
import com.ditchoom.address.Dial
import com.ditchoom.address.Port
import com.ditchoom.buffer.ByteCount
import com.ditchoom.buffer.MiB
import com.ditchoom.io.testkit.contract.ContractFactory
import com.ditchoom.outcome.LossKind
import com.ditchoom.outcome.orReturn
import com.ditchoom.tcp.testkit.contract.BrokenEnds
import com.ditchoom.tcp.testkit.contract.CloseDrains
import com.ditchoom.tcp.testkit.contract.CloseSees
import com.ditchoom.tcp.testkit.contract.RealEngineRig
import com.ditchoom.tcp.testkit.contract.TcpCloseContract
import com.ditchoom.tcp.testkit.contract.TcpCloseRig
import com.ditchoom.tcp.testkit.contract.TcpPair
import com.ditchoom.testkit.FakeTcpConnection
import com.ditchoom.testkit.net.FakeNetwork
import com.ditchoom.testkit.net.bind
import com.ditchoom.testkit.net.connect
import com.ditchoom.transport.InternalSocketApi
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestResult
import kotlinx.coroutines.test.runTest
import kotlin.test.fail

/** What a close says, on this platform's own engine over loopback: the JVM and Android selector loop, Network.framework, Node, epoll. */
class TcpCloseContractTests :
    TcpCloseContract(
        WhereTcpIs(RealEngineRig(LoopbackPairs(tls = false), sees = if (engineNeverSeesArrival) CloseSees.Never else CloseSees.MayNot)),
    )

/** [rig] on a platform that gives an app sockets; a browser and Wasm have none, and no case to run. */
private class WhereTcpIs(
    private val rig: TcpCloseRig,
) : TcpCloseRig by rig {
    override fun run(body: suspend CoroutineScope.(pairs: ContractFactory<TcpPair>) -> Unit): TestResult =
        if (tcpAvailable()) rig.run(body) else runTest { }
}

/** The same cases on the test kit's fake network, which sees what its peer took: a close that lost nothing is `Clean.Confirmed`, exactly. */
class FakeNetworkCloseContractTests : TcpCloseContract(FakeNetworkCloseRig())

/** Pairs of connections of one [FakeNetwork], on the virtual time of the test that runs the rig. */
private class FakeNetworkPairs(
    private val net: FakeNetwork,
) : ContractFactory<TcpPair> {
    private val arrivals = Channel<TcpConnection>(Channel.UNLIMITED)
    private val serving = ArrayList<Job>()
    private val made = ArrayList<TcpConnection>()
    private var next = 9200

    override suspend fun create(): TcpPair {
        val port = next++
        net.host("peer.test") {
            serving +=
                launch {
                    val server =
                        net
                            .bind(BindTo.anyAddress(Port(port)), ServerTls.Plaintext, config = net.config())
                            .orReturn { fail("not bound: $it") }
                    server.serve {
                        arrivals.send(this)
                        awaitCancellation()
                    }
                }
        }
        val client =
            net
                .connect(Dial("peer.test", port), ClientTls.Plaintext, config = net.config())
                .orReturn { fail("not connected: $it") }
        made += client
        return TcpPair(client, arrivals.receive())
    }

    override suspend fun dispose() {
        for (c in made) c.abort()
        for (j in serving) j.cancel()
    }
}

private class FakeNetworkCloseRig : TcpCloseRig {
    override val sees: CloseSees get() = CloseSees.Arrivals
    override val brokenEnds: BrokenEnds get() = BrokenEnds.Lost
    override val drains: CloseDrains get() = CloseDrains.NotAtAll
    override val unreadBytes: ByteCount get() = 1.MiB

    override fun run(body: suspend CoroutineScope.(pairs: ContractFactory<TcpPair>) -> Unit): TestResult =
        runTest {
            val pairs = FakeNetworkPairs(FakeNetwork(this))
            try {
                body(pairs)
            } finally {
                pairs.dispose()
            }
        }

    /** The fake's sends are held: what is written stays owed, as it does to a peer that does not read. */
    override suspend fun peerStopsTaking(pair: TcpPair) = (pair.client.engine as FakeTcpConnection).stallSends()

    override suspend fun untilWritesAreStuck() = Unit

    /** The path loses the connection: the client's link ends with `End.Lost`. */
    override suspend fun breakTheConnection(pair: TcpPair) = (pair.client.engine as FakeTcpConnection).lose(LossKind.Other)
}
