package com.ditchoom.tcp

import com.ditchoom.address.Dial
import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.deterministic
import com.ditchoom.leakkit.leaked
import com.ditchoom.outcome.End
import com.ditchoom.transport.TransportConfig
import com.ditchoom.transport.isClosedFailure
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeout
import kotlin.test.Test
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * A TLS connection closed by one coroutine while another waits in a write the peer does not take: the write ends with the close, and
 * with it the last use of the descriptor. The peer reads nothing until the write has ended, so nothing but the close can end it. The
 * close does not wait beside the write.
 */
class LinuxTlsCloseWhileWritingTests {
    @Test
    fun aCloseEndsAWriteThePeerDoesNotTake() = aWaitingWriteIsEndedBy(LinuxEngine.Epoll) { close() }

    @Test
    fun aCloseEndsAWriteThePeerDoesNotTakeOnTheRing() = aWaitingWriteIsEndedBy(LinuxEngine.Ring) { close() }

    /** The end of our direction comes after every byte written, so it waits for that write; the close ends both, and neither succeeds. */
    @Test
    fun aCloseEndsAWriteThePeerDoesNotTakeAndTheEndOfOurDirectionBehindIt() = theEndBehindAWaitingWriteEndsWithIt(LinuxEngine.Epoll)

    @Test
    fun aCloseEndsAWriteThePeerDoesNotTakeAndTheEndOfOurDirectionBehindItOnTheRing() = theEndBehindAWaitingWriteEndsWithIt(LinuxEngine.Ring)

    private fun theEndBehindAWaitingWriteEndsWithIt(engine: LinuxEngine) =
        aWaitingWriteIsEndedBy(engine) {
            // Not dispatched, so it returns here at its first wait.
            val ended = CoroutineScope(Dispatchers.Default).async(start = CoroutineStart.UNDISPATCHED) { closeWrite() }
            assertTrue(!ended.isCompleted, "our direction ended beside a write that still waits")
            close()
            assertIs<End>(
                withTimeout(
                    HANG_GUARD,
                ) { ended.await() }.fold({ error("our direction ended behind a record that did not go out") }, { it }),
            )
        }

    private fun aWaitingWriteIsEndedBy(
        engine: LinuxEngine,
        end: suspend TcpConnection.() -> Unit,
    ) = runTestNoTimeSkipping(timeout = 120.seconds) {
        val written = CompletableDeferred<Unit>()
        withTlsServer(
            LinuxTlsCloseWhileWritingTests::class,
            handler = {
                written.await()
                abort()
            },
        ) { port ->
            val client =
                engine.client(
                    TcpConfig.client(
                        TransportConfig.Default
                            .leaked()
                            .withConnectTimeout(10.seconds),
                        tls = TlsConfig.Insecure,
                    ),
                )
            client.open(Dial("127.0.0.1", port))
            val message = BufferFactory.deterministic().allocate(SIZE.bytes)
            message.position(SIZE) // what it holds does not matter
            message.resetForRead()
            try {
                val write =
                    CoroutineScope(Dispatchers.Default).async {
                        // swallowed-cause-ok: what it threw is what the test looks at
                        runCatching {
                            while (message.hasRemaining()) client.writeAvailable(message, Duration.INFINITE)
                        }
                    }
                withTimeout(HANG_GUARD) { while (!client.hasAWriteWaiting()) delay(1.milliseconds) }
                client.end()
                val ending = withTimeout(HANG_GUARD) { write.await() }.exceptionOrNull()
                assertTrue(ending.isClosedFailure(), "the write ended with: $ending")
            } finally {
                written.complete(Unit)
                client.abort()
            }
            message.freeNativeMemory()
        }
    }

    private companion object {
        val HANG_GUARD = 20.seconds
        const val SIZE = 64 * 1024 * 1024
    }
}
