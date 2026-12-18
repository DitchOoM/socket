package com.ditchoom.tcp

import com.ditchoom.io.Deadline
import com.ditchoom.io.read
import com.ditchoom.leakkit.leaked
import com.ditchoom.outcome.Failure
import com.ditchoom.transport.PlatformTcpListener
import com.ditchoom.transport.TcpConnection
import com.ditchoom.transport.TransportConfig
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.test.Test
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

/**
 * On Node, closing a server destroys the connections it accepted. A read waiting on one of them must end then: the
 * destroy removes the socket's listeners, so no `close` event will ever come to end it. It used to wait forever, and a
 * test whose server handler read until the peer finished never completed when the server closed first.
 */
class NodeServerCloseEndsReadsTests {
    @Test
    fun aReadOnAnAcceptedConnectionEndsWhenTheServerCloses() =
        runTestNoTimeSkipping {
            val server = PlatformTcpListener.allocate()
            val accepted = server.bindLoopback()
            val reading = CompletableDeferred<Unit>()
            val readEnded = CompletableDeferred<Result<Failure?>>()
            launch(Dispatchers.Default) {
                accepted.collect { client ->
                    launch {
                        reading.complete(Unit)
                        readEnded.complete(runCatching { client.read(Deadline.UntilClosed) { skip() }.fold({ null }, { it }) })
                    }
                }
            }
            val client = TcpConnection.allocate(TransportConfig.Default.leaked())
            client.open(server.port(), "127.0.0.1")
            withTimeout(5.seconds) { reading.await() }
            server.close()
            val ended = withTimeout(5.seconds) { readEnded.await() }
            assertTrue(ended.isFailure || ended.getOrNull() != null, "the read ended without data, was $ended")
            client.close()
        }

    @Test
    fun closeEndsWhenTheAcceptCollectorWasCancelledJustBefore() =
        runTestNoTimeSkipping {
            // The order is forced: on Node's one thread, `cancel` only schedules the collector's end, and `close` runs
            // to its wait for the server's `close` event before that end (the flow's `awaitClose`) runs. That end used to
            // remove every listener of the server, the one `close` waits on included, so `close` waited forever.
            val server = PlatformTcpListener.allocate()
            val accepted = server.bindLoopback()
            val collecting = CompletableDeferred<Unit>()
            val serving =
                launch(Dispatchers.Default) {
                    accepted.collect { client ->
                        collecting.complete(Unit)
                        client.close()
                    }
                }
            val client = TcpConnection.allocate(TransportConfig.Default.leaked())
            client.open(server.port(), "127.0.0.1")
            withTimeout(5.seconds) { collecting.await() }
            serving.cancel()
            assertNotNull(withTimeoutOrNull(5.seconds) { server.close() }, "close never ended")
            client.close()
        }
}
