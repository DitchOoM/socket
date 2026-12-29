@file:OptIn(kotlinx.coroutines.DelicateCoroutinesApi::class, kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package com.ditchoom.tcp

import com.ditchoom.address.Dial
import com.ditchoom.leakkit.leaked
import com.ditchoom.tcp.internal.seat.SeatTcpClientConnection
import com.ditchoom.transport.NetworkBinding
import com.ditchoom.transport.TransportConfig
import com.ditchoom.transport.TransportException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.Runnable
import kotlinx.coroutines.launch
import java.net.InetAddress
import java.util.concurrent.atomic.AtomicInteger
import javax.net.ssl.SSLServerSocket
import javax.net.ssl.SSLSocket
import kotlin.concurrent.thread
import kotlin.coroutines.CoroutineContext
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

/**
 * A connection ended before each step of its opener, one run for each: an open that returns hands over an open connection, and any other fails.
 * The last of those steps comes when the TLS handshake is over and the opener has not returned.
 */
class ClosedAsItOpensTests {
    /** Runs what it is given in order, and [before] ahead of the step number [at]. */
    private class Stepping(
        private val at: Int,
        private val before: () -> Unit,
    ) : CoroutineDispatcher() {
        private val lane = Dispatchers.Default.limitedParallelism(1)
        val steps = AtomicInteger()

        override fun dispatch(
            context: CoroutineContext,
            block: Runnable,
        ) = lane.dispatch(
            context,
            Runnable {
                if (steps.getAndIncrement() == at) before()
                block.run()
            },
        )
    }

    /** What an open came to, and whether its connection was open then. */
    private class Opening(
        val result: Result<Unit>,
        val openAtReturn: Boolean,
    )

    @Test
    fun anOpenThatReturnsHandsOverAnOpenConnection() =
        atEveryStep(
            before = { client, _ -> client.abort() },
        ) { client, opening, step ->
            if (opening.result.isSuccess) {
                assertTrue(opening.openAtReturn, "ended before $step, and the open returned")
            } else {
                assertIs<TransportException>(opening.result.exceptionOrNull())
            }
            client.close()
        }

    /** The opener's caller is cancelled: a socket the dial had won by then is closed, as nobody else has it. */
    @Test
    fun anOpenWhoseCallerIsCancelledLeavesNoSocketOpen() =
        atEveryStep(
            before = { _, opener -> opener.cancel() },
        ) { client, opening, step ->
            if (opening.result.isSuccess) {
                client.close()
            } else {
                assertIs<CancellationException>(opening.result.exceptionOrNull())
                assertFalse(client.isOpen && client.nioChannel.isOpen, "cancelled before $step, and its socket is open")
            }
        }

    private fun atEveryStep(
        before: (client: SeatTcpClientConnection, opener: Job) -> Unit,
        look: suspend (client: SeatTcpClientConnection, opening: Opening, step: String) -> Unit,
    ) = runTestNoTimeSkipping(timeout = 60.seconds) {
        val listening =
            testServerTlsContext().serverSocketFactory.createServerSocket(0, 50, InetAddress.getLoopbackAddress()) as SSLServerSocket
        listening.use { server ->
            thread(isDaemon = true, name = "handshakes") {
                while (!server.isClosed) {
                    // swallowed-cause-ok: the client under test ends the handshake wherever its step falls
                    runCatching { (server.accept() as SSLSocket).use { it.startHandshake() } }
                }
            }
            var at = 0
            var ended = 0
            while (true) {
                val client =
                    SeatTcpClientConnection(
                        TcpConfig.client(TransportConfig.Default.leaked(), TlsConfig.Insecure),
                        NetworkBinding.DefaultRoute,
                    )
                val opener = Job()
                val stepping = Stepping(at) { before(client, opener) }
                val answer = CompletableDeferred<Opening>()
                CoroutineScope(stepping + opener).launch(start = CoroutineStart.ATOMIC) {
                    val opened = runCatching { client.open(Dial("127.0.0.1", server.localPort)) }
                    answer.complete(Opening(opened, client.isOpen))
                }
                val opening = answer.await()
                if (opening.result.isFailure) ended++
                look(client, opening, "step $at of ${stepping.steps.get()}")
                // No step was left to end it before.
                if (stepping.steps.get() <= at) break
                at++
            }
            assertTrue(ended > 0, "no open was ended")
        }
    }
}
