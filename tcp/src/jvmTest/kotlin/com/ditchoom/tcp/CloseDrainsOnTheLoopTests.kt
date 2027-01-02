@file:OptIn(InternalSocketApi::class, InternalIoApi::class, com.ditchoom.sansio.ExperimentalSansIoApi::class)

package com.ditchoom.tcp

import com.ditchoom.address.Dial
import com.ditchoom.io.Clocks
import com.ditchoom.io.InternalIoApi
import com.ditchoom.tcp.internal.seat.GOODBYE_LIMIT
import com.ditchoom.tcp.internal.seat.SeatTcpConnection
import com.ditchoom.transport.InternalSocketApi
import com.ditchoom.transport.TransportConfig
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import java.net.InetAddress
import java.net.ServerSocket
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * Many connections closing at once while their peers stay silent: the loops wait for each peer's end (the closes return, no
 * thread waits for any of them), and the descriptors are released when the goodbye's limit passes on the connection's clock.
 */
class CloseDrainsOnTheLoopTests {
    private fun liveThreads(): Set<Thread> =
        Thread
            .getAllStackTraces()
            .keys
            .filter { it.isAlive }
            .toSet()

    /** Threads of the pools that run coroutines are bounded by their own size, whatever the connections: not what this test counts. */
    private fun Thread.isPooled() = name.startsWith("DefaultDispatcher-worker") || name.startsWith("ForkJoinPool")

    @Test
    fun manyClosesAtOnceHoldNoThreadAndTheDescriptorsGoAtTheLimit() =
        runTestNoTimeSkipping(timeout = 120.seconds) {
            val clock = ControlledClock()
            val config = TransportConfig.Default.withClocks(Clocks(clock, Clocks.System.wall))
            ServerSocket(0, CONNECTIONS, InetAddress.getByName("127.0.0.1")).use { listener ->
                // The backlog holds the connections, so every client is connected before any peer accepts.
                val clients =
                    (0 until CONNECTIONS).map {
                        TcpConnection
                            .connect(
                                Dial("127.0.0.1", listener.localPort),
                                ClientTls.Plaintext,
                                config = config,
                            ).fold({ c -> c }, { why -> error("$why") })
                    }
                val accepted = withContext(Dispatchers.IO) { (0 until CONNECTIONS).map { listener.accept() } }
                val channels = clients.map { (it.engine as SeatTcpConnection).nioChannel }
                val before = liveThreads()
                clients.forEach { it.closeInBackground() }
                // Each peer sees the FIN our close sent, and then holds its end open: every connection is draining on its loop.
                withContext(Dispatchers.IO) {
                    accepted.forEach { peer -> assertEquals(-1, withTimeout(HANG_GUARD) { peer.getInputStream().read() }) }
                }
                assertTrue(channels.all { it.isOpen }, "a channel closed before the peer's end or the limit")
                val grown = (liveThreads() - before).filterNot { it.isPooled() }
                assertTrue(grown.isEmpty(), "closing $CONNECTIONS connections started threads: ${grown.map { it.name }}")
                // The limit passes on the connection's clock, with every peer still silent: the loops close every descriptor.
                clock.advance(GOODBYE_LIMIT)
                withTimeout(HANG_GUARD) { while (channels.any { it.isOpen }) delay(5.milliseconds) }
                accepted.forEach { it.close() }
            }
        }

    private companion object {
        val HANG_GUARD = 60.seconds
        const val CONNECTIONS = 100
    }
}
