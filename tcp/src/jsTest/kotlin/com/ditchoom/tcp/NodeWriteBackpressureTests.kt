@file:OptIn(InternalSocketApi::class)

package com.ditchoom.tcp

import com.ditchoom.address.Dial
import com.ditchoom.buffer.bytes
import com.ditchoom.io.Deadline
import com.ditchoom.leakkit.leaked
import com.ditchoom.outcome.orReturn
import com.ditchoom.tcp.harness.NonDrainingPeer
import com.ditchoom.tcp.harness.WriteOutcome
import com.ditchoom.tcp.harness.writeOutcome
import com.ditchoom.transport.InternalSocketApi
import com.ditchoom.transport.TransportConfig
import com.ditchoom.transport.TransportException
import com.ditchoom.transport.TransportFailure
import kotlinx.coroutines.CompletableDeferred
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/**
 * Node's write-timeout contract (RFC_WRITE_TIMEOUT_CONTRACT.md) against a **raw** `net` server whose accepted sockets
 * get no `'data'` listener and so never read; the common [com.ditchoom.tcp.harness.WriteTimeoutContractTests] run the
 * same contract against our own `TcpListener`, whose connections pause until a read wants more. Proves:
 *  - the `UntilClosed`/infinite default **suspends** on back-pressure (RFC §1);
 *  - an opt-in `Bounded(d)` write **throws [SocketTimeoutException] and auto-closes** (RFC §2–§4).
 */
class NodeWriteBackpressureTests {
    private val deadline = 1.seconds
    private val watchdog = 6.seconds
    private val suspendObservation = 3.seconds

    private fun clientConfig(policy: Deadline) =
        TcpConfig.client(
            TransportConfig.Default
                .leaked()
                .withWritePolicy(
                    policy,
                ).withConnectTimeout(5.seconds),
            options = TcpOptions.Default.withSendBuffer(NonDrainingPeer.SMALL_SOCKET_BUFFER.bytes),
        )

    /** Starts a raw `net` server that never reads its accepted sockets; returns it with its bound port. */
    private suspend fun startPausedPeer(): Pair<Server, Int> {
        val portReady = CompletableDeferred<Int>()
        val server =
            nodeNet().createServer { socket ->
                // Hold the connection but attach no 'data' listener, so it stays paused and never drains.
                // Swallow errors so a reset during teardown doesn't crash the process.
                socket.on("error") { _ -> }
            }
        server.listen(port = 0, host = "127.0.0.1") {
            portReady.complete(server.address()!!.port)
        }
        return server to portReady.await()
    }

    @Test
    fun untilClosedWriteToPausedPeerSuspends() =
        runTestNoTimeSkipping {
            val (server, port) = startPausedPeer()
            val client =
                TcpConnection
                    .connect(
                        Dial("localhost", port),
                        clientConfig(Deadline.UntilClosed),
                    ).orReturn { error("no connection: $it") }
            try {
                val outcome = client.writeOutcome(deadline = Duration.INFINITE, watchdog = suspendObservation)
                assertTrue(
                    outcome is WriteOutcome.WatchdogExpired,
                    "UntilClosed write to a paused Node peer did not suspend on back-pressure (RFC write §1). " +
                        "Outcome: $outcome",
                )
            } finally {
                client.abort()
                server.close {}
            }
        }

    @Test
    fun boundedWriteToPausedPeerTimesOutAndCloses() =
        runTestNoTimeSkipping {
            val (server, port) = startPausedPeer()
            val client =
                TcpConnection
                    .connect(
                        Dial("localhost", port),
                        clientConfig(Deadline.Within(deadline)),
                    ).orReturn { error("no connection: $it") }
            try {
                val outcome = client.writeOutcome(deadline, watchdog)
                assertTrue(
                    outcome is WriteOutcome.Threw,
                    "Bounded($deadline) write to a paused Node peer did not time out (RFC write §2). Outcome: $outcome",
                )
                assertTrue(
                    (outcome.error is TransportException && outcome.error.failure is TransportFailure.Timeout),
                    "write-timeout surfaced as ${outcome.error::class.simpleName}, not SocketTimeoutException " +
                        "(RFC write §3). Error: ${outcome.error}",
                )
                assertFalse(
                    client.life() == TcpConnectionLife.Open,
                    "connection stayed open after a bounded write-timeout — it must be destructive (RFC write §4)",
                )
            } finally {
                client.abort()
                server.close {}
            }
        }
}
