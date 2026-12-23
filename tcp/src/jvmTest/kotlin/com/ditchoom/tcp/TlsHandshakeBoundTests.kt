@file:OptIn(com.ditchoom.sansio.ExperimentalSansIoApi::class)

package com.ditchoom.tcp

import com.ditchoom.io.Clocks
import com.ditchoom.leakkit.leaked
import com.ditchoom.transport.TransportConfig
import com.ditchoom.transport.TransportFailure
import com.ditchoom.transport.Unreachable
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import java.net.InetAddress
import java.net.ServerSocket
import java.util.concurrent.CountDownLatch
import kotlin.test.Test
import kotlin.test.assertIs
import kotlin.time.Duration.Companion.seconds

/**
 * The client's TLS handshake is bounded as a whole under the dial's budget, on the clock the config holds. Each read of the
 * handshake takes no budget of its own; the one bound is the dial's, so moving the held clock past it ends the dial as
 * [TransportFailure.Timeout.Connect] (as Apple's whole-open bound does), never a hang and never a per-read failure.
 */
class TlsHandshakeBoundTests {
    @Test
    fun aHandshakeThatNeverCompletesEndsAtTheDialBudget() =
        runTestNoTimeSkipping(timeout = 30.seconds) {
            val clock = ControlledClock()
            val budget = 5.seconds
            val config =
                TransportConfig.Default
                    .leaked()
                    .withConnectTimeout(budget)
                    .withClocks(Clocks(clock, Clocks.System.wall))

            // A peer that completes the TCP connect, reads the ClientHello, then sends only the start of a handshake
            // record: the handshake is under way, and not done, when the clock is moved.
            val listener = ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))
            val heard = CountDownLatch(1)
            val peer =
                Thread {
                    val socket = listener.accept()
                    try {
                        socket.getInputStream().read(ByteArray(1 shl 12))
                        // handshake record (22), TLS 1.2 version, length 0x1000, then four body bytes and nothing more.
                        socket.getOutputStream().write(byteArrayOf(0x16, 0x03, 0x03, 0x10, 0x00, 0x02, 0x00, 0x00, 0x00))
                        socket.getOutputStream().flush()
                        heard.countDown()
                        // Block reading until the client closes (no timed wait): it never sends more, so this returns at the end.
                        socket.getInputStream().read(ByteArray(1 shl 12))
                        // swallowed-cause-ok: the client went or the test ended the peer; the peer thread reports nothing
                    } catch (_: Throwable) {
                        Unit
                    } finally {
                        socket.close()
                    }
                }.apply { isDaemon = true }
            peer.start()

            try {
                val why =
                    withContext(Dispatchers.IO) {
                        val dial =
                            async { dialFailure("127.0.0.1", listener.localPort, config, tls = TlsConfig.Insecure) }
                        withContext(Dispatchers.Default) { heard.await() }
                        // The handshake is under way and parked for the peer's next bytes; the only timer left is the dial's bound.
                        clock.advance(budget + 1.seconds)
                        withTimeout(20.seconds) { dial.await() }
                    }
                val unreachable = assertIs<Unreachable>(why, "was $why")
                val timeout = assertIs<TransportFailure.Timeout.Connect>(unreachable.why, "was ${unreachable.why}")
                kotlin.test.assertEquals(budget, timeout.deadline)
            } finally {
                listener.close()
            }
        }
}
