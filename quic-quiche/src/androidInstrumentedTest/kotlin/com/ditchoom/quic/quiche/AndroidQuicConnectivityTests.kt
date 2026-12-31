package com.ditchoom.quic.quiche

import androidx.test.ext.junit.runners.AndroidJUnit4
import com.ditchoom.address.Dial
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.readText
import com.ditchoom.buffer.writeText
import com.ditchoom.io.Deadline
import com.ditchoom.leakkit.leaked
import com.ditchoom.outcome.getOrElse
import com.ditchoom.quic.IdleTimeout
import com.ditchoom.quic.QuicClientOptions
import com.ditchoom.quic.QuicConnect
import com.ditchoom.quic.ScopedRead
import com.ditchoom.quic.SendEnd
import com.ditchoom.quic.StreamWrite
import com.ditchoom.quic.describe
import com.ditchoom.quic.getOrElse
import com.ditchoom.quic.openStream
import com.ditchoom.quic.readEach
import com.ditchoom.quic.trust.QuicCertificateCheck
import com.ditchoom.testkit.flight.recordedBlocking
import com.ditchoom.transport.TransportConfig
import com.ditchoom.transport.tls.ApplicationProtocol
import kotlinx.coroutines.Dispatchers
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

/**
 * Android QUIC connectivity tests against the local `quic-echo` docker
 * harness service (`test-harness/quic-echo/`).
 *
 * CI runs this via `.github/workflows/android_integration.yaml`, which
 * brings up the docker harness on the host (`14433/udp` published on
 * loopback) before the emulator boots. That published port is the
 * [EndpointOrigin.DockerContract] fallback, and an emulator reaches it
 * through its built-in `10.0.2.2` alias — neither half of which exists
 * on a physical device, where the address is computed on the host and
 * carried down instead. See [HarnessEndpoints].
 *
 * For local dev:
 *   docker compose -f test-harness/docker-compose.yml up -d --wait quic-echo
 *   ./gradlew :quic-quiche:connectedDebugAndroidTest
 *   docker compose -f test-harness/docker-compose.yml down -v
 *
 * `:quic-quiche:androidQuicIntegrationTest` is the other path
 * (it starts a host-side `QuicEchoTestServer` JVM process, works out
 * which host address this device can reach it on, probes that address,
 * and passes it down) and is the only one that works on real hardware.
 */
@RunWith(AndroidJUnit4::class)
class AndroidQuicConnectivityTests {
    private lateinit var server: HarnessEndpoint

    private val testQuicOptions =
        QuicClientOptions.Default
            .withApplicationProtocols(listOf(ApplicationProtocol("test")))
            .withCertificateCheck(QuicCertificateCheck.Skipped)
            .withIdleTimeout((IdleTimeout.After.of(10.seconds) as IdleTimeout.After.Made.Ok).timeout)

    /**
     * Resolve the harness address and prove something answers there, or record a typed skip.
     *
     * Each cause names itself — no harness started, no route from this device, a broken JNI native — and `recordSkip`'s
     * gate decides which of them is allowed to be a skip at all.
     */
    @Before
    fun checkServerReachable() {
        val harness = HarnessEndpoints.quicEcho.addressOrSkip(AndroidQuicConnectivityTests::class)
        server = harness.endpoint
        // A connect answers an unanswered harness as a value; a native that will not load raises, and is an error here,
        // not a skip: this lane packages the .so into the test APK.
        when (
            val probe =
                recordedBlocking(
                    Dispatchers.IO,
                ) { connectQuicOnCore(peer(), testQuicOptions, TransportConfig.Default.leaked(), 5.seconds) { } }
        ) {
            is QuicConnect.Connected -> Unit
            is QuicConnect.NotConnected -> harness.skipUnanswered(AndroidQuicConnectivityTests::class, NotAnswered(probe))
        }
    }

    private fun peer() = Dial(server.host, server.port)

    @Test
    fun connectToLocalServer() =
        recordedBlocking(Dispatchers.IO) {
            val connect =
                connectQuicOnCore(
                    peer(),
                    testQuicOptions,
                    TransportConfig.Default.leaked(),
                    10.seconds,
                ) { it.handshake.applicationProtocol }
            assertEquals(ApplicationProtocol("test"), assertIs<QuicConnect.Connected<ApplicationProtocol>>(connect, "$connect").value)
        }

    @Test
    fun echoOverQuic() =
        recordedBlocking(Dispatchers.IO) {
            val connect =
                connectQuicOnCore(peer(), testQuicOptions, TransportConfig.Default.leaked(), 10.seconds) { connection ->
                    connection
                        .openStream {
                            val out = connection.bufferFactory.allocate(5.bytes)
                            try {
                                out.writeText("hello")
                                out.resetForRead()
                                assertEquals<StreamWrite>(
                                    StreamWrite.Written,
                                    send.seam.write(out, SendEnd.Finish, Deadline.Within(5.seconds)),
                                )
                            } finally {
                                out.freeNativeMemory()
                            }
                            val echoed = StringBuilder()
                            val end = receive.seam.readEach { echoed.append(it.readText(it.remaining())) }
                            assertEquals<ScopedRead.NoData>(ScopedRead.End.PeerFinished, end)
                            echoed.toString()
                        }.getOrElse { throw AssertionError("no stream: $it") }
                }
            assertEquals("hello", assertIs<QuicConnect.Connected<String>>(connect, "$connect").value)
        }

    /**
     * Active connection migration (RFC 9000 §9) on the Android/JNI runtime, the real-device counterpart of
     * `CoreActiveMoveEchoTests.aStreamEchoesAcrossAMoveToAFreshPort`, which runs the same [echoAcrossAMove]: the
     * connection's parts on its loop move it onto a fresh local port toward the same docker quic-echo server, exercising
     * the JNI socket opening, path probing and the server's path routing; the stream must still round-trip.
     */
    @Test
    fun streamSurvivesActiveMigration() =
        recordedBlocking(Dispatchers.IO) {
            val echo = echoAcrossAMove(server.host, server.port, testQuicOptions, ::wildcardOf)
            assertEquals("before", echo.before)
            assertIs<MoveOutcome.Moved>(echo.outcome, echo.outcome.describe())
            assertTrue(echo.outcome.port in 1..65535, "moved to ${echo.outcome.describe()}")
            assertEquals("after", echo.after, "stream did not round-trip after migration")
        }
}

/** A harness connect that answered [answer], as the cause a skip names. */
internal class NotAnswered(
    val answer: QuicConnect.NotConnected,
) : Exception("$answer")
