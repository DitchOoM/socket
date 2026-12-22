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
import com.ditchoom.outcome.orReturn
import com.ditchoom.transport.InternalSocketApi
import com.ditchoom.transport.NameResolution
import com.ditchoom.transport.Resolution
import com.ditchoom.transport.TransportConfig
import com.ditchoom.transport.orThrow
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

    /**
     * Serves echo on [servingHost] at a port, then runs [body] with it; nothing to race when a family is absent.
     *
     * "Refused" is made by construction, never by hoping the port is free: once the serving family has its port, [refusedHost]
     * gets a socket of ours bound to that same number and never listening, which the kernel answers with a reset and which
     * nobody else can take while it is held. If some other process already holds the number on the refused family, the pair
     * is dropped and another port is tried.
     */
    private suspend fun withServing(
        servingHost: String,
        refusedHost: String,
        body: suspend (port: Int) -> Unit,
    ) {
        val failures = ArrayList<String>()
        repeat(20) {
            val serving = PlatformTcpListener.allocate()
            val accepted =
                try {
                    serving.bind(BindTo.at(IpAddress(servingHost), LocalPort.Ephemeral))
                } catch (e: Throwable) {
                    println("SKIPPED: this host cannot bind $servingHost, so there is no $refusedHost/$servingHost pair to race ($e)")
                    return
                }
            val blocker = java.net.Socket()
            val held =
                try {
                    blocker.reuseAddress = false
                    blocker.bind(InetSocketAddress(InetAddress.getByName(refusedHost), serving.port().number))
                    true
                } catch (e: Throwable) {
                    failures += "${serving.port().number}: $e"
                    false
                }
            if (!held) {
                // Another process owns that number on the refused family (or the family is absent): pick another port.
                // swallowed-cause-ok: best-effort close in cleanup; what the test asserts has already been read
                runCatching { blocker.close() }
                serving.close()
                return@repeat
            }
            try {
                serveAndRun(serving, accepted, serving.port().number, body)
            } finally {
                // swallowed-cause-ok: best-effort close in cleanup; what the test asserts has already been read
                runCatching { blocker.close() }
            }
            return
        }
        val causes = failures.joinToString("; ")
        error("no port free on both $refusedHost and $servingHost after 20 tries; the $refusedHost bind failed with: $causes")
    }

    private suspend fun serveAndRun(
        serving: PlatformTcpListener,
        accepted: kotlinx.coroutines.flow.Flow<TcpConnection>,
        port: Int,
        body: suspend (port: Int) -> Unit,
    ) {
        val scope = CoroutineScope(Dispatchers.Default + Job())
        try {
            scope.launch {
                accepted.serveEach { client ->
                    client.readString().let { text -> client.write { writeText(text) } }.orThrow()
                }
            }
            body(port)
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
            write { writeText("dual") }.orThrow()
            assertEquals("dual", readString(), "the answering family is the one serving")
        }.orReturn { error("no connection: $it") }
        return took
    }

    /**
     * What the kernel does with a dial to a port held bound and not listening: Linux answers a reset (refused at once); macOS
     * drops the SYN, so there the held port makes the first family silent and the next starts one Connection Attempt Delay later.
     * Either is deterministic because nobody else can take the port; which one this host does is asked of the host, not assumed.
     */
    private fun heldPortIsRefusedAtOnce(
        host: String,
        port: Int,
    ): Boolean =
        try {
            java.net.Socket().use { it.connect(InetSocketAddress(host, port), 300) }
            false
        } catch (e: java.net.ConnectException) {
            true
        } catch (e: Throwable) {
            false
        }

    private suspend fun refusedFirst(
        refusedHost: String,
        servingHost: String,
    ) = withServing(servingHost, refusedHost) { port ->
        // The refused family holds this port bound and not listening, so its attempt is reset at once.
        val refusedAtOnce = heldPortIsRefusedAtOnce(refusedHost, port)
        val took = connectAndEcho(port, listOf(family(refusedHost), family(servingHost)))
        println("dual-stack race, $refusedHost first (refusedAtOnce=$refusedAtOnce): took=$took")
        if (refusedAtOnce) {
            assertTrue(took < 240.milliseconds, "a refusal starts the next attempt at once, not after the 250 ms delay: $took")
        } else {
            assertTrue(took < 2.seconds, "a silent first family costs the Connection Attempt Delay and no more: $took")
        }
    }

    @Test
    fun aRefusedIPv6FirstFamilyFallsBackToIPv4AtOnce() =
        runTestNoTimeSkipping(timeout = 60.seconds) body@{
            if (!tcpAvailable()) return@body
            refusedFirst(v6, v4)
        }

    @Test
    fun aRefusedIPv4FirstFamilyFallsBackToIPv6AtOnce() =
        runTestNoTimeSkipping(timeout = 60.seconds) body@{
            if (!tcpAvailable()) return@body
            refusedFirst(v4, v6)
        }

    @Test
    fun theRefusedFamilysPortCannotBeTakenByAnotherProcessWhileTheRaceRuns() =
        runTestNoTimeSkipping(timeout = 60.seconds) body@{
            if (!tcpAvailable()) return@body
            for ((refused, serving) in listOf(v4 to v6, v6 to v4)) {
                var ran = false
                withServing(serving, refused) { port ->
                    ran = true
                    // A foreign listener on the refused family and this number must be impossible, or "refused" is luck.
                    val foreign = runCatching { java.net.ServerSocket(port, 1, InetAddress.getByName(refused)) }
                    foreign.getOrNull()?.close()
                    assertTrue(foreign.isFailure, "another listener took $refused:$port while the test held it")
                    val took = connectAndEcho(port, listOf(family(refused), family(serving)))
                    assertTrue(took < 2.seconds, "the serving family answers whichever way the held port behaves: $took")
                }
                if (!ran) println("no $refused/$serving pair on this host")
            }
        }

    @Test
    fun aFirstFamilyWhoseSynIsDroppedFallsBackAfterTheAttemptDelay() =
        runTestNoTimeSkipping(timeout = 60.seconds) body@{
            if (!tcpAvailable()) return@body
            if (!System.getProperty("os.name").orEmpty().startsWith("Linux")) {
                println("SKIPPED aFirstFamilyWhoseSynIsDropped...: only Linux drops the SYN of a full accept queue; macOS answers a reset")
                return@body
            }
            // A JDK listener on IPv6 that never accepts, queue of one; fill it so the next SYN is dropped. Its port number must
            // also be free on IPv4 for the serving side: when another process holds it there, pick another number.
            var stalled: java.net.ServerSocket? = null
            var serving: PlatformTcpListener? = null
            var accepted: kotlinx.coroutines.flow.Flow<TcpConnection>? = null
            val failures = ArrayList<String>()
            for (attempt in 0 until 20) {
                val candidate =
                    try {
                        java.net.ServerSocket(0, 1, InetAddress.getByName(v6))
                    } catch (e: Throwable) {
                        println("SKIPPED aFirstFamilyWhoseSynIsDropped...: this host has no IPv6 loopback ($e)")
                        return@body
                    }
                val listener = PlatformTcpListener.allocate()
                try {
                    accepted = listener.bind(BindTo.at(IpAddress(v4), Port(candidate.localPort)))
                    stalled = candidate
                    serving = listener
                    break
                } catch (e: Throwable) {
                    failures += "port ${candidate.localPort}: $e"
                    candidate.close()
                    listener.close()
                }
            }
            val stalledSocket =
                stalled
                    ?: error("no port free on both $v6 and $v4 after 20 tries; the $v4 bind failed with: ${failures.joinToString("; ")}")
            val held = ArrayList<java.net.Socket>()
            try {
                repeat(6) {
                    val filler = java.net.Socket()
                    held += filler
                    runCatching { filler.connect(InetSocketAddress(v6, stalledSocket.localPort), 300) }
                }
                val scope = CoroutineScope(Dispatchers.Default + Job())
                try {
                    scope.launch {
                        accepted!!.serveEach { client ->
                            client.readString().let { text -> client.write { writeText(text) } }.orThrow()
                        }
                    }
                    val took = connectAndEcho(stalledSocket.localPort, listOf(family(v6), family(v4)))
                    println("dual-stack race, $v6 SYN dropped first: took=$took")
                    assertTrue(took >= 200.milliseconds, "a stalled first family costs the Connection Attempt Delay (250 ms): $took")
                    assertTrue(took < 2.seconds, "and no more than the next attempt's own connect: $took")
                } finally {
                    scope.cancel()
                    serving!!.close()
                }
            } finally {
                held.forEach { runCatching { it.close() } }
                stalledSocket.close()
            }
        }
}
