package com.ditchoom.tcp

import com.ditchoom.address.Dial
import com.ditchoom.address.Port
import com.ditchoom.leakkit.leaked
import com.ditchoom.transport.TransportConfig
import com.ditchoom.transport.readBuffer
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertIs
import kotlin.time.Duration.Companion.seconds

/**
 * A server that fails on a peer that is not the test's own client says so. This is the shape of the
 * `nullBytesInData` failure: another socket connects to the server's port and closes at once, the
 * server accepts it first and reads end-of-stream within milliseconds.
 */
class AcceptLogTests {
    @Test
    fun aServerThatFailsOnAStrangerSaysItWasNotThisTestsClient() =
        runTestNoTimeSkipping {
            if (!tcpAvailable()) return@runTestNoTimeSkipping
            val server = PlatformTcpListener.allocate()
            val serverFlow = server.bindLoopback()
            val elsewhere = PlatformTcpListener.allocate()
            elsewhere.bindLoopback()
            val accepts = AcceptLog()
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            try {
                val served = scope.async { serverFlow.serveEach(accepts) { it.readBuffer(5.seconds) } }

                val stranger = TcpConnection.allocate(TransportConfig.Default.leaked().withConnectTimeout(5.seconds))
                stranger.open(Dial("127.0.0.1", server.port()))
                stranger.close()

                // The test's own client is connected elsewhere, so the stranger is the only peer this
                // server can accept: which one it sees first is then not a race.
                val client = TcpConnection.allocate(TransportConfig.Default.leaked().withConnectTimeout(5.seconds))
                client.open(Dial("127.0.0.1", elsewhere.port()))
                accepts.client(client.asTestConnection())

                val failure = assertIs<AssertionError>(runCatching { served.await() }.exceptionOrNull())
                val message = failure.message.orEmpty()
                assertContains(message, "#1 is NOT this test's client", message = message)
                assertContains(
                    message,
                    "this test's client connected from local port ${client.localPort().number()} to ${elsewhere.port()}",
                    message = message,
                )
                assertContains(message, "server handler for #1 threw", message = message)
                client.close()
            } finally {
                scope.cancel()
                server.close()
                elsewhere.close()
            }
        }

    /** A stranger's local port, given at once to this test's client on its way to another server: still not this test's client. */
    @Test
    fun aStrangersPortThatThisTestsClientGotNextIsNotTakenForItsClient() =
        runTest {
            val accepts = AcceptLog()
            accepts.client(Between(local = SHARED, remote = ELSEWHERE))
            val message = failureOf(accepts, Between(local = SERVER, remote = SHARED))
            assertContains(message, "#1 is NOT this test's client", message = message)
        }

    @Test
    fun theConnectionWithBothPortsOfThisTestsClientIsItsClient() =
        runTest {
            val accepts = AcceptLog()
            accepts.client(Between(local = SHARED, remote = SERVER))
            val message = failureOf(accepts, Between(local = SERVER, remote = SHARED))
            assertContains(message, "#1 IS this test's client", message = message)
        }

    private suspend fun failureOf(
        accepts: AcceptLog,
        accepted: TcpEngine,
    ): String =
        assertIs<AssertionError>(runCatching { accepts.serve(accepted) { error("the handler failed") } }.exceptionOrNull())
            .message
            .orEmpty()

    /** A connection known by its two ports and nothing else. */
    private class Between(
        private val local: Int,
        private val remote: Int,
    ) : TcpEngine by MockTcpClientConnection() {
        override suspend fun localPort(): ConnectionPort = ConnectionPort.Known(Port(local))

        override suspend fun remotePort(): ConnectionPort = ConnectionPort.Known(Port(remote))
    }

    private companion object {
        const val SHARED = 47_310
        const val SERVER = 46_465
        const val ELSEWHERE = 45_339
    }
}
