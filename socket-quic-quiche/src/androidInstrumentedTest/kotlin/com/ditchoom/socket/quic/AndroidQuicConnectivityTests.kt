package com.ditchoom.socket.quic

import androidx.test.ext.junit.runners.AndroidJUnit4
import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Charset
import com.ditchoom.buffer.Default
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import kotlin.test.assertIs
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
 *   ./gradlew :socket-quic-quiche:connectedDebugAndroidTest
 *   docker compose -f test-harness/docker-compose.yml down -v
 *
 * `:socket-quic-quiche:androidQuicIntegrationTest` is the other path
 * (it starts a host-side `QuicEchoTestServer` JVM process, works out
 * which host address this device can reach it on, probes that address,
 * and passes it down) and is the only one that works on real hardware.
 */
@RunWith(AndroidJUnit4::class)
class AndroidQuicConnectivityTests {
    private lateinit var server: HarnessEndpoint

    private val testQuicOptions =
        QuicOptions(
            alpnProtocols = listOf("test"),
            verifyPeer = false,
            idleTimeout = 10.seconds,
        )

    /**
     * Resolve the harness address and prove something answers there, or record a typed skip.
     *
     * This used to be `try { connect() } catch (_: Throwable) { assumeTrue(…, false) }`, which
     * reported every one of those causes — no harness started, no route from this device, a broken
     * JNI native — as the same invisible green tick. Each now names itself, and `recordSkip`'s gate
     * decides which of them is allowed to be a skip at all.
     */
    @Before
    fun checkServerReachable() {
        val harness = HarnessEndpoints.quicEcho.addressOrSkip(AndroidQuicConnectivityTests::class)
        server = harness.endpoint
        try {
            runBlocking(Dispatchers.IO) {
                withQuicConnection(server.host, server.port, testQuicOptions, timeout = 5.seconds) {}
            }
        } catch (t: Throwable) {
            // A native that will not load is not an unreachable harness, and the fix for it is not a
            // routing fix. Distinguishing them is the whole point of the sealed SkipReason — and this
            // lane packages the .so into the test APK, so it is an error here, not a skip.
            if (generateSequence(t) { it.cause }.any { it is UnsatisfiedLinkError }) throw t
            harness.skipUnanswered(AndroidQuicConnectivityTests::class, t)
        }
    }

    @Test
    fun connectToLocalServer() =
        runBlocking(Dispatchers.IO) {
            withQuicConnection(server.host, server.port, testQuicOptions, timeout = 10.seconds) {
                // If we reach here, handshake completed successfully
            }
        }

    @Test
    fun echoOverQuic() =
        runBlocking(Dispatchers.IO) {
            withQuicConnection(server.host, server.port, testQuicOptions, timeout = 10.seconds) {
                val stream = openStream()
                val sendBuf = BufferFactory.Default.allocate(5)
                sendBuf.writeString("hello", Charset.UTF8)
                sendBuf.resetForRead()
                stream.write(sendBuf, 5.seconds)

                val response = stream.read(5.seconds) { it.remaining() }
                assertIs<ScopedReadResult.Data<Int>>(response)

                stream.close()
            }
        }
}
