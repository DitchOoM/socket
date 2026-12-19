package com.ditchoom.tcp

import com.ditchoom.address.Dial
import com.ditchoom.leakkit.leaked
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
import kotlin.time.Duration.Companion.seconds

/** Closing a Node server stops it accepting and keeps what it accepted, as on every platform (TcpOwnerTests). */
class NodeServerCloseTests {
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
            client.open(Dial("127.0.0.1", server.port()))
            withTimeout(5.seconds) { collecting.await() }
            serving.cancel()
            assertNotNull(withTimeoutOrNull(5.seconds) { server.close() }, "close never ended")
            client.close()
        }
}
