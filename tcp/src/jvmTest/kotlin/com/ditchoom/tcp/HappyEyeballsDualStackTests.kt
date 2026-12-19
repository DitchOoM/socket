@file:OptIn(InternalSocketApi::class)

package com.ditchoom.tcp

import com.ditchoom.address.BindTo
import com.ditchoom.address.Dial
import com.ditchoom.address.IpAddress
import com.ditchoom.address.LocalPort
import com.ditchoom.address.Port
import com.ditchoom.buffer.writeText
import com.ditchoom.io.write
import com.ditchoom.leakkit.leaked
import com.ditchoom.outcome.getOrElse
import com.ditchoom.outcome.orReturn
import com.ditchoom.transport.InternalSocketApi
import com.ditchoom.transport.NameResolution
import com.ditchoom.transport.Resolution
import com.ditchoom.transport.TransportConfig
import com.ditchoom.transport.readString
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import java.net.InetAddress
import java.net.InetSocketAddress
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource

/**
 * RFC 8305 section 5 against real sockets, once, in both directions on one dual-stack loopback: the first family of the
 * resolver's answer does not answer and the other family serves. The racer's own rows are virtual time in
 * `HappyEyeballsTable`; this shows the same fallback with real kernels.
 *
 * Two ways for a family not to answer, because kernels differ: a closed port is refused at once, so the next attempt starts
 * at once (any OS); a listener whose accept queue is full has its SYN dropped, so the next attempt starts one Connection
 * Attempt Delay later (Linux; macOS answers RST instead, which is the first case again). JVM-only because the library's own
 * listener always accepts, so a family that never accepts needs the JDK's.
 */
class HappyEyeballsDualStackTests {
    private val v4 = "127.0.0.1"
    private val v6 = "::1"

    private fun tcpAvailable() = networkCapabilities().transports.contains(TransportKind.TCP)

    private fun family(host: String) = IpAddress(host)

    /** Serves echo on [servingHost] at an ephemeral port, then runs [body] with the port; nothing to race when the family is absent. */
    private suspend fun withServing(
        servingHost: String,
        body: suspend (port: Int) -> Unit,
    ) {
        val serving = PlatformTcpListener.allocate()
        val accepted =
            try {
                serving.bind(BindTo.at(IpAddress(servingHost), LocalPort.Ephemeral))
            } catch (e: Throwable) {
                return // no such family on this host (a container without IPv6)
            }
        val scope = CoroutineScope(Dispatchers.Default + Job())
        try {
            scope.launch {
                accepted.serveEach { client ->
                    client.readString().let { text -> client.write { writeText(text) } }.getOrElse { error("not written: $it") }
                }
            }
            body(serving.port().number)
        } finally {
            scope.cancel()
            serving.close()
        }
    }

    private suspend fun connectAndEcho(
        port: Int,
        order: List<IpAddress>,
    ): kotlin.time.Duration {
        val config =
            TransportConfig.Default
                .leaked()
                .withConnectTimeout(5.seconds)
                .withNameResolution(NameResolution.Via { Resolution.Resolved(order) })
        val started = TimeSource.Monotonic.markNow()
        var took = 0.seconds
        connectTcp(Dial("dual.example", port), config) {
            took = started.elapsedNow()
            write { writeText("dual") }.getOrElse { error("not written: $it") }
            assertEquals("dual", readString(), "the answering family is the one serving")
        }.orReturn { error("no connection: $it") }
        return took
    }

    private suspend fun refusedFirst(
        refusedHost: String,
        servingHost: String,
    ) = withServing(servingHost) { port ->
        // Nothing listens on the refused family at this port: its attempt fails at once.
        val took = connectAndEcho(port, listOf(family(refusedHost), family(servingHost)))
        println("dual-stack race, $refusedHost refused first: took=$took")
        assertTrue(took < 240.milliseconds, "a refusal starts the next attempt at once, not after the 250 ms delay: $took")
    }

    @Test
    fun aRefusedIPv6FirstFamilyFallsBackToIPv4AtOnce() =
        runTestNoTimeSkipping(timeout = 60.seconds) {
            if (!tcpAvailable()) return@runTestNoTimeSkipping
            refusedFirst(v6, v4)
        }

    @Test
    fun aRefusedIPv4FirstFamilyFallsBackToIPv6AtOnce() =
        runTestNoTimeSkipping(timeout = 60.seconds) {
            if (!tcpAvailable()) return@runTestNoTimeSkipping
            refusedFirst(v4, v6)
        }

    @Test
    fun aFirstFamilyWhoseSynIsDroppedFallsBackAfterTheAttemptDelay() =
        runTestNoTimeSkipping(timeout = 60.seconds) {
            if (!tcpAvailable() || !System.getProperty("os.name").orEmpty().startsWith("Linux")) return@runTestNoTimeSkipping
            // A JDK listener on IPv6 that never accepts, queue of one; fill it so the next SYN is dropped.
            val stalled =
                try {
                    java.net.ServerSocket(0, 1, InetAddress.getByName(v6))
                } catch (e: Throwable) {
                    return@runTestNoTimeSkipping
                }
            val held = ArrayList<java.net.Socket>()
            try {
                repeat(6) {
                    val filler = java.net.Socket()
                    held += filler
                    runCatching { filler.connect(InetSocketAddress(v6, stalled.localPort), 300) }
                }
                val serving = PlatformTcpListener.allocate()
                val accepted =
                    try {
                        serving.bind(BindTo.at(IpAddress(v4), Port(stalled.localPort)))
                    } catch (e: Throwable) {
                        return@runTestNoTimeSkipping
                    }
                val scope = CoroutineScope(Dispatchers.Default + Job())
                try {
                    scope.launch {
                        accepted.serveEach { client ->
                            client.readString().let { text -> client.write { writeText(text) } }.getOrElse { error("not written: $it") }
                        }
                    }
                    val took = connectAndEcho(stalled.localPort, listOf(family(v6), family(v4)))
                    println("dual-stack race, $v6 SYN dropped first: took=$took")
                    assertTrue(took >= 200.milliseconds, "a stalled first family costs the Connection Attempt Delay (250 ms): $took")
                    assertTrue(took < 2.seconds, "and no more than the next attempt's own connect: $took")
                } finally {
                    scope.cancel()
                    serving.close()
                }
            } finally {
                held.forEach { runCatching { it.close() } }
                stalled.close()
            }
        }
}
