package com.ditchoom.tcp.harness

import com.ditchoom.address.Dial
import com.ditchoom.buffer.readText
import com.ditchoom.buffer.writeText
import com.ditchoom.io.write
import com.ditchoom.leakkit.leaked
import com.ditchoom.outcome.orReturn
import com.ditchoom.tcp.TcpOptions
import com.ditchoom.tcp.TlsConfig
import com.ditchoom.tcp.assertTlsRefused
import com.ditchoom.tcp.connectTcp
import com.ditchoom.tcp.dialFailure
import com.ditchoom.tcp.harnessHost
import com.ditchoom.tcp.requireHarness
import com.ditchoom.tcp.runTestNoTimeSkipping
import com.ditchoom.transport.TransportConfig
import com.ditchoom.transport.orThrow
import com.ditchoom.transport.readBuffer
import kotlin.test.Test
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

/**
 * The server name the client sends (issue 311). The harness's SNI-strict vhost (port 14503) has no default server: it serves
 * `localhost` and refuses every handshake that names another host or none (`ssl_reject_handshake on`). A client that wipes the
 * implicit SNI, as a v2 bug did, is refused; a client that dials an IP address sends none (RFC 6066 section 3) and is refused too.
 *
 * Needs the compose harness; skips itself when the stack is not up (the harness lane runs it).
 */
class SniStrictHarnessTests {
    @Test
    fun aNameDialedIsSentAndTheVhostForItAnswers() =
        runTestNoTimeSkipping {
            if (!requireHarness(SniStrictHarnessTests::class)) return@runTestNoTimeSkipping
            connectTcp(
                Dial("localhost", HarnessConfig.tlsSniStrictPort),
                TransportConfig.Default.leaked().withConnectTimeout(5.seconds),
                tls = TlsConfig.Default,
                options = TcpOptions.Default.withNoDelay(),
            ) {
                write { writeText("GET / HTTP/1.1\r\nHost: localhost\r\nConnection: close\r\n\r\n") }.orThrow()
                val text = readBuffer(5.seconds).let { it.readText(it.remaining()) }
                // Only the vhost named localhost answers with this body: the name reached the server.
                assertTrue(text.startsWith("HTTP/") && "tls-sni-localhost" in text, "the localhost vhost did not answer: ${text.take(80)}")
            }.orReturn { error("no connection: $it") }
        }

    @Test
    fun anIpAddressDialedSendsNoNameAndTheHandshakeIsRefused() =
        runTestNoTimeSkipping {
            if (!requireHarness(SniStrictHarnessTests::class)) return@runTestNoTimeSkipping
            assertTlsRefused(
                dialFailure(
                    harnessHost(),
                    HarnessConfig.tlsSniStrictPort,
                    TransportConfig.Default.leaked().withConnectTimeout(5.seconds),
                    tls = TlsConfig.Default,
                    options = TcpOptions.Default.withNoDelay(),
                ),
            )
        }
}
