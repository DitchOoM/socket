@file:OptIn(InternalSocketApi::class)

package com.ditchoom.tcp

import com.ditchoom.outcome.orReturn
import com.ditchoom.tcp.nio.SelectorTcpListener
import com.ditchoom.transport.InternalSocketApi
import com.ditchoom.transport.PlatformTcpListener
import com.ditchoom.transport.TcpConnection
import com.ditchoom.transport.readString
import com.ditchoom.transport.writeString
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import java.net.ConnectException
import java.net.InetSocketAddress
import java.net.Socket
import java.net.SocketException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

/** What `PlatformTcpListener.allocate` returns on the JVM, and how that listener behaves. */
class TcpListenerAllocateTests {
    @Test
    fun allocateReturnsTheLoopSeatedListener() {
        assertIs<SelectorTcpListener>(PlatformTcpListener.allocate())
    }

    @Test
    fun aNonBlockingListenerRoundTripsThroughTheLoops() =
        runBlocking(Dispatchers.IO) {
            withTimeout(15.seconds) {
                val server = SelectorTcpListener()
                val accepted = server.bind(0, "127.0.0.1")
                val echo =
                    launch {
                        val client = accepted.first()
                        try {
                            client.writeString(client.readString())
                        } finally {
                            client.close()
                        }
                    }
                val client = TcpConnection.connect("127.0.0.1", server.port()).orReturn { error("no connection: $it") }
                try {
                    client.writeString("hello")
                    assertEquals("hello", client.readString())
                } finally {
                    client.close()
                }
                echo.join()
                server.close()
            }
        }

    @Test
    fun closingAListenerEndsItsAcceptFlow() =
        runBlocking(Dispatchers.IO) {
            withTimeout(15.seconds) {
                val server = SelectorTcpListener()
                val flow = server.bind(0, "127.0.0.1")
                val ended = CompletableDeferred<Unit>()
                val collector =
                    launch {
                        flow.collect { }
                        ended.complete(Unit)
                    }
                delay(200)
                server.close()
                ended.await()
                collector.join()
                assertTrue(!server.isListening())
            }
        }

    @Test
    fun aCancelledCollectorClosesTheListener() =
        runBlocking(Dispatchers.IO) {
            withTimeout(15.seconds) {
                val server = SelectorTcpListener()
                val flow = server.bind(0, "127.0.0.1")
                val port = server.port()
                val collector = launch { flow.collect { } }
                delay(200)
                collector.cancel()
                collector.join()
                var refused = false
                repeat(50) {
                    if (!refused) {
                        try {
                            Socket().use { it.connect(InetSocketAddress("127.0.0.1", port), 500) }
                            delay(50)
                        } catch (_: ConnectException) {
                            refused = true
                        } catch (_: SocketException) {
                            // A connect the kernel queued just before the close is reset by it: the listener is gone too.
                            refused = true
                        }
                    }
                }
                assertTrue(refused, "the listener still accepted connections after its collector was cancelled")
            }
        }
}
