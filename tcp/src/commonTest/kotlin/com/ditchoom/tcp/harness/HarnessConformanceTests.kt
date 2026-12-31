package com.ditchoom.tcp.harness

import com.ditchoom.address.Dial
import com.ditchoom.buffer.readText
import com.ditchoom.buffer.toReadBuffer
import com.ditchoom.buffer.writeText
import com.ditchoom.io.Deadline
import com.ditchoom.io.write
import com.ditchoom.leakkit.leaked
import com.ditchoom.outcome.orReturn
import com.ditchoom.tcp.ClientTls
import com.ditchoom.tcp.connectTcp
import com.ditchoom.tcp.harnessHost
import com.ditchoom.tcp.requireHarness
import com.ditchoom.tcp.runTestNoTimeSkipping
import com.ditchoom.tcp.writeOrThrow
import com.ditchoom.transport.TransportConfig
import com.ditchoom.transport.orThrow
import com.ditchoom.transport.readBuffer
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

/**
 * Phase 1 conformance suite: tests that talk to the local docker-compose
 * harness instead of the public internet. Same `commonTest` source set,
 * so every platform with `FULL_SOCKET_ACCESS` runs the identical
 * assertions against the identical endpoints.
 *
 * Each test short-circuits via [isHarnessAvailable] when the stack isn't
 * up (no Docker locally, Windows runner, `HARNESS_DISABLED=true`, …) so
 * the suite stays green without the harness.
 */
class HarnessConformanceTests {
    /**
     * L0 round-trip on the TCP echo (`HarnessConfig.echoPort`). The cheapest
     * end-to-end signal that connect / write / read / close all work against
     * a real peer — no public-host flakiness, no decode fragility.
     */
    @Test
    fun harnessEchoRoundTrip() =
        runTestNoTimeSkipping {
            if (!requireHarness(HarnessConformanceTests::class)) return@runTestNoTimeSkipping
            val payload = "harness-echo-roundtrip"
            val echoed =
                connectTcp(
                    Dial(harnessHost(), HarnessConfig.echoPort),
                    ClientTls.Plaintext,
                    config = TransportConfig.Default.leaked().withConnectTimeout(5.seconds),
                ) {
                    val socket = this
                    socket.write(Deadline.Within(2.seconds)) { writeText(payload) }.orThrow()
                    val buf = socket.readBuffer(2.seconds)
                    buf.readText(buf.remaining())
                }.orReturn { error("no connection: $it") }
            assertTrue(
                echoed.startsWith(payload),
                "expected echoed payload to start with '$payload', got '$echoed'",
            )
        }

    /**
     * L0 HTTP GET against the harness nginx (`HarnessConfig.httpPort`) —
     * deterministic equivalent of the legacy `httpRawSocket*` public-host
     * tests. Asserts on the ASCII status-line bytes only, so it is
     * insensitive to where the kernel happens to split the response into
     * TCP reads (the UTF-8 straddle that bit `tlsWithSni`).
     */
    @Test
    fun harnessHttpStatusLine() =
        runTestNoTimeSkipping {
            if (!requireHarness(HarnessConformanceTests::class)) return@runTestNoTimeSkipping
            val prefix =
                connectTcp(
                    Dial(harnessHost(), HarnessConfig.httpPort),
                    ClientTls.Plaintext,
                    config = TransportConfig.Default.leaked().withConnectTimeout(5.seconds),
                ) {
                    val socket = this
                    val request =
                        "GET /get HTTP/1.1\r\nHost: ${harnessHost()}\r\nConnection: close\r\n\r\n"
                            .toReadBuffer()
                    socket.writeOrThrow(request, 2.seconds)
                    val firstChunk = socket.readBuffer(5.seconds)
                    buildString {
                        repeat(minOf(5, firstChunk.remaining())) {
                            append(firstChunk.readByte().toInt().toChar())
                        }
                    }
                }.orReturn { error("no connection: $it") }
            assertEquals("HTTP/", prefix, "expected HTTP/ status-line prefix")
        }
}
