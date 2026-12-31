@file:OptIn(InternalSocketApi::class)

package com.ditchoom.tcp.edge

import com.ditchoom.address.Backlog
import com.ditchoom.address.BindTo
import com.ditchoom.address.Dial
import com.ditchoom.address.Port
import com.ditchoom.io.testkit.edge.HostSystem
import com.ditchoom.outcome.Failure
import com.ditchoom.outcome.Outcome
import com.ditchoom.tcp.ClientTls
import com.ditchoom.tcp.ServerTls
import com.ditchoom.tcp.TcpConnection
import com.ditchoom.testkit.net.FakeNetwork
import com.ditchoom.testkit.net.NetworkEdge.ClientsPastTheAcceptQueue.Does
import com.ditchoom.testkit.net.bind
import com.ditchoom.testkit.net.connect
import com.ditchoom.transport.InternalSocketApi
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestResult
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals

/** The fake network told to be a system meets that system's edges. */
internal abstract class FakeNetworkEdgeContract(
    private val system: HostSystem,
) : NetworkEdgeContract() {
    override fun asking(ask: suspend (AskedNetwork) -> Unit): TestResult = runTest { ask(Fake(this, system)) }

    /** Exact: the queue's length connects, and every other dial comes to what the system does. */
    override fun crowded(
        does: Does,
        queue: Int,
        dialled: List<Dialled>,
        said: String,
    ) {
        val expected = List(queue) { Dialled.Connected } + List(dialled.size - queue) { does.pastTheQueue() }
        assertEquals(expected, dialled.sortedBy { it != Dialled.Connected }, said)
    }

    /** A server that is slow to accept, bound as the library binds without a number, loses nobody of a burst: on macOS and Windows the queue asked for decides. */
    @Test
    fun aBurstThatComesBeforeTheServerAcceptsIsServedWhole() =
        runTest {
            val accept = CompletableDeferred<Unit>()
            val net = FakeNetwork(this, system)
            net.host(SERVER) {
                launch {
                    net.bind(BindTo.anyAddress(Port(PORT)), ServerTls.Plaintext).fold({
                        accept.await()
                        it.serve { }
                    }, { error("not bound: $it") })
                }
            }
            val dialled = net.dialAll(this, clients = 100)
            accept.complete(Unit)
            runCurrent()
            assertEquals(List(100) { Dialled.Connected }, dialled.toList())
        }

    private class Fake(
        private val test: TestScope,
        override val system: HostSystem,
    ) : AskedNetwork {
        override suspend fun crowd(
            queue: Int,
            clients: Int,
        ): List<Dialled> {
            val net = FakeNetwork(test, system)
            val asked = (Backlog.AtMost.of(queue) as Backlog.AtMost.Made.Ok).backlog
            net.host(SERVER) {
                launch {
                    net
                        .bind(
                            BindTo.anyAddress(Port(PORT)),
                            ServerTls.Plaintext,
                            backlog = asked,
                        ).fold({ }, { error("not bound: $it") })
                }
            }
            return net.dialAll(test, clients).toList()
        }
    }

    protected companion object {
        const val SERVER = "server.test"
        const val PORT = 7000
    }
}

internal class FakeLinuxEdgeTests : FakeNetworkEdgeContract(HostSystem.Linux)

internal class FakeMacOsEdgeTests : FakeNetworkEdgeContract(HostSystem.MacOs)

internal class FakeWindowsEdgeTests : FakeNetworkEdgeContract(HostSystem.Windows)

/** What [clients] dials started at once have come to when the network has nothing left to do now. */
@OptIn(ExperimentalCoroutinesApi::class)
private fun FakeNetwork.dialAll(
    test: TestScope,
    clients: Int,
): Array<Dialled> {
    val dialled = Array(clients) { Dialled.Waiting }
    repeat(clients) { n ->
        test.backgroundScope.launch {
            val came: Outcome<TcpConnection, Failure> = connect(Dial("server.test", 7000), ClientTls.Plaintext)
            dialled[n] = Dialled.of(came)
        }
    }
    test.runCurrent()
    return dialled
}
