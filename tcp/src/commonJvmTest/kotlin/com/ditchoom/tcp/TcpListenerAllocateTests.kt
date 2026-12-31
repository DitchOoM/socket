@file:OptIn(InternalSocketApi::class)

package com.ditchoom.tcp

import com.ditchoom.address.BindTo
import com.ditchoom.address.Dial
import com.ditchoom.address.IpAddress
import com.ditchoom.address.LocalPort
import com.ditchoom.buffer.writeText
import com.ditchoom.io.write
import com.ditchoom.outcome.orReturn
import com.ditchoom.tcp.nio.SelectorTcpListener
import com.ditchoom.transport.InternalSocketApi
import com.ditchoom.transport.orThrow
import com.ditchoom.transport.readString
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
                val accepted = server.bind(BindTo.at(IpAddress("127.0.0.1"), LocalPort.Ephemeral))
                val echo =
                    launch {
                        val client = accepted.first()
                        try {
                            client.readString().let { text -> client.write { writeText(text) } }.orThrow()
                        } finally {
                            client.close()
                        }
                    }
                val client =
                    TcpConnection
                        .connect(
                            Dial("127.0.0.1", server.port()),
                            ClientTls.Plaintext,
                        ).orReturn { error("no connection: $it") }
                try {
                    client.write { writeText("hello") }.orThrow()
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
                val flow = server.bind(BindTo.at(IpAddress("127.0.0.1"), LocalPort.Ephemeral))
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
                val flow = server.bind(BindTo.at(IpAddress("127.0.0.1"), LocalPort.Ephemeral))
                val port = server.port().number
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
