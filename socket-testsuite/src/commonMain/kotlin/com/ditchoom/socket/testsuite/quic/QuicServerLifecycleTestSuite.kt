package com.ditchoom.socket.testsuite.quic

import com.ditchoom.socket.ApplicationProtocol
import com.ditchoom.socket.quic.IdleTimeout
import com.ditchoom.socket.quic.IncomingStreams
import com.ditchoom.socket.quic.QuicConnection
import com.ditchoom.socket.quic.QuicConnectionEnd
import com.ditchoom.socket.quic.QuicListener
import com.ditchoom.socket.quic.QuicOptions
import com.ditchoom.socket.quic.QuicTlsConfig
import com.ditchoom.socket.quic.StreamWrite
import com.ditchoom.socket.quic.readEach
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.test.Test
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.time.Duration.Companion.seconds

/**
 * Platform-neutral lifecycle invariants of a [QuicListener] and its connections, all externally observable: close
 * returns, handlers end, cycles don't hang. Platform subclasses supply [testTlsConfig] (and optionally [wrapTestBody]
 * for skip-on-missing-native-lib) and inherit every test.
 */
abstract class QuicServerLifecycleTestSuite {
    abstract fun testTlsConfig(): QuicTlsConfig

    /** Platform hook for skip-on-missing-native-lib semantics. */
    protected open suspend fun wrapTestBody(block: suspend () -> Unit): Unit = block()

    protected val testQuicOptions =
        QuicOptions(
            applicationProtocols = listOf(ApplicationProtocol("test")),
            verifyPeer = false,
            idleTimeout = IdleTimeout.After(10.seconds),
        )

    @Test
    fun serverCloseReturnsWithinTwoSeconds() =
        runQuicTest {
            wrapTestBody {
                // Closing a listener with no client activity completes promptly.
                withTimeout(2.seconds) { withListener(testTlsConfig(), testQuicOptions) { } }
            }
        }

    @Test
    fun closeWhileConnectionsBlockingDoesNotDeadlock() =
        runQuicTest {
            wrapTestBody {
                // handleConnections waits for a connection that never comes. Closing the listener must end it, whether or
                // not its coroutine has been scheduled yet.
                var handlerJob: Job? = null
                withTimeout(2.seconds) {
                    withListener(testTlsConfig(), testQuicOptions) { listener ->
                        handlerJob = launch { listener.handleConnections { } }
                    }
                }
                val result = withTimeoutOrNull(2.seconds) { assertNotNull(handlerJob).join() }
                assertNotNull(result, "handleConnections did not return after its listener closed")
            }
        }

    @Test
    fun multipleBindCloseCyclesCompletePromptly() =
        runQuicTest {
            wrapTestBody {
                // Each cycle individually bounded, so a hang names its cycle rather than exhausting the test's clock.
                repeat(10) { withTimeout(2.seconds) { withListener(testTlsConfig(), testQuicOptions) { } } }
            }
        }

    /**
     * A peer handling the streams the other side opens ([QuicConnection.handleStreams]) is released when the
     * connection ends, not left waiting until the caller's own timeout.
     *
     * Here the connection ends by its idle timeout. The client opens a stream, then handles incoming streams while idle;
     * when the idle timer fires the connection ends and handleStreams returns that end.
     */
    @Test
    fun streamsFlowCompletesWhenConnectionCloses() =
        runQuicTest {
            wrapTestBody {
                val opts =
                    QuicOptions(
                        applicationProtocols = listOf(ApplicationProtocol("test")),
                        verifyPeer = false,
                        idleTimeout = IdleTimeout.After(3.seconds),
                        incomingStreams = IncomingStreams.Accept(),
                    )
                withListener(testTlsConfig(), opts) { listener ->
                    val accepted = CompletableDeferred<Unit>()
                    val serving =
                        launch {
                            // Take the client's stream, then stay, so the connection ends by the idle timer, not a return.
                            listener.handleConnections { connection ->
                                connection.handleStreams {
                                    accepted.complete(Unit)
                                    awaitCancellation()
                                }
                            }
                        }
                    try {
                        val end =
                            withConnection("127.0.0.1", listener.port, opts, timeout = 10.seconds.scaled) { connection ->
                                val (send, _) = connection.openStream().orFail()
                                assertIs<StreamWrite.Written>(send.writeText("hi")) // a stream on the server, then go idle
                                accepted.await()
                                // A hang here trips the withTimeout, whose TimeoutCancellationException is not the end
                                // asserted below.
                                withTimeout(8.seconds.scaled) { connection.handleStreams { receiveOf(it).seam.readEach { } } }
                            }
                        assertIs<QuicConnectionEnd.TimedOut.Idle>(end, "handleStreams returns the idle end")
                    } finally {
                        serving.cancel()
                    }
                }
            }
        }
}
