@file:OptIn(InternalSocketApi::class)

package com.ditchoom.tcp

import com.ditchoom.leakkit.leaked
import com.ditchoom.transport.InternalSocketApi
import com.ditchoom.transport.TransportConfig
import com.ditchoom.transport.TransportFailure
import com.ditchoom.transport.Unreachable
import java.net.InetSocketAddress
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.time.Duration.Companion.seconds

/**
 * A real engine enforces the connect timeout, against a destination on this machine that stays silent by construction, so no
 * outside network decides the outcome. The shape (what the outcome is) is `ConnectShapeTests` in virtual time; this shows the
 * real selector loop ends a dial that nothing answers at its limit, as exactly `Unreachable(Timeout.Connect)`.
 *
 * Silent by construction, per kernel: macOS drops the SYN sent to a loopback port that is bound and never listens; Linux and Windows
 * answer that with a reset, so there a listener whose accept queue is full (queue of one, filled) drops it.
 */
class ConnectTimeoutRealTests {
    @Test
    fun aDialNothingAnswersEndsAtItsConnectTimeoutAsATimeout() =
        runTestNoTimeSkipping(timeout = 30.seconds) {
            if (!networkCapabilities().transports.contains(TransportKind.TCP)) return@runTestNoTimeSkipping
            val os = System.getProperty("os.name").orEmpty()
            // Linux answers a SYN to a bound port with a reset, and Windows does too (seen: a dial to a bound, unlistening port is refused at
            // once), so on both a listener whose accept queue is full is the silent destination.
            val fullQueue = os.startsWith("Linux") || os.startsWith("Windows")
            val fillers = ArrayList<java.net.Socket>()
            val silent: AutoCloseable
            val port: Int
            if (fullQueue) {
                val full = java.net.ServerSocket(0, 1, java.net.InetAddress.getByName("127.0.0.1"))
                silent = full
                port = full.localPort
                repeat(6) {
                    val filler = java.net.Socket()
                    fillers += filler
                    // swallowed-cause-ok: the backlog is being filled; a filler that times out is the point
                    runCatching { filler.connect(InetSocketAddress("127.0.0.1", port), 300) }
                }
            } else {
                val bound = java.net.Socket()
                bound.bind(InetSocketAddress("127.0.0.1", 0))
                silent = bound
                port = bound.localPort
            }
            try {
                val config = TransportConfig.Default.leaked().withConnectTimeout(1.seconds)
                val why = assertIs<Unreachable>(dialFailure("127.0.0.1", port, config))
                val timeout = assertIs<TransportFailure.Timeout.Connect>(why.why, "was ${why.why}")
                assertEquals(1.seconds, timeout.deadline)
            } finally {
                fillers.forEach { runCatching { it.close() } }
                silent.close()
            }
        }
}
