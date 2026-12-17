package com.ditchoom.tcp.harness

import com.ditchoom.buffer.toReadBuffer
import com.ditchoom.leakkit.leaked
import com.ditchoom.outcome.orReturn
import com.ditchoom.tcp.assertTlsRefused
import com.ditchoom.tcp.connect
import com.ditchoom.tcp.dialFailure
import com.ditchoom.tcp.harnessHost
import com.ditchoom.tcp.isHarnessAvailable
import com.ditchoom.tcp.runTestNoTimeSkipping
import com.ditchoom.transport.TcpConnection
import com.ditchoom.transport.TlsConfig
import com.ditchoom.transport.TransportConfig
import com.ditchoom.transport.readBuffer
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

/**
 * Phase 2 conformance suite: drives the TLS-cert matrix served by
 * `test-harness/tls/`. Five cert scenarios × strict/lenient = ten
 * deterministic TLS assertions, no public internet involved.
 *
 *  - **valid** signed by harness-root  → 14443
 *  - **self-signed**                   → 14453
 *  - **expired** (backdated)           → 14463
 *  - **wrong-host** (SAN ≠ 127.0.0.1)  → 14473
 *  - **untrusted-root** (other CA)     → 14483
 *
 * Skipped silently when the harness isn't running (see [isHarnessAvailable]).
 *
 * **Valid-path tests use `TlsConfig.Default`** and exercise the
 * platform's default cert-validation path against the harness self-signed CA.
 * They **require the harness root CA** (`test-harness/tls/certs/ca.crt`) to be
 * trusted by the platform. Locally, no CA is injected, so these tests **fail**
 * with a cert-validation error — that failure tells you the CA-injection step
 * is missing, which is intentional (better a loud local failure than a silent
 * skip that masks a CI regression).
 *
 * Inject the harness CA locally:
 * ```
 * sudo cp test-harness/tls/certs/ca.crt /usr/local/share/ca-certificates/harness-root.crt
 * sudo update-ca-certificates
 * sudo keytool -importcert -trustcacerts \
 *     -file test-harness/tls/certs/ca.crt \
 *     -alias harness-root \
 *     -keystore "$JAVA_HOME/lib/security/cacerts" \
 *     -storepass changeit -noprompt
 * # macOS:
 * sudo security add-trusted-cert -d -r trustRoot \
 *     -k /Library/Keychains/System.keychain test-harness/tls/certs/ca.crt
 * ```
 *
 * Linux K/N needs none of this: the test task puts the system roots plus the harness root in `SSL_CERT_FILE`, which the
 * Linux client honours.
 *
 * CI wires this automatically; see `.github/workflows/review.yaml`'s
 * "Trust harness CA" steps. The four *rejection* scenarios below have always
 * used `TlsConfig.Default` and don't depend on what's trusted.
 */
class TlsConformanceTests {
    // ── valid ─────────────────────────────────────────────────────────────────

    /**
     * TLS handshake completes against the valid (harness-root-signed) cert
     * using default cert validation. Requires the harness root CA in the
     * platform's trust store; see the class-level KDoc for local-injection
     * commands and the CI counterpart.
     */
    @Test
    fun tlsHarnessValidPassesWithDefault() =
        runTestNoTimeSkipping {
            if (!isHarnessAvailable()) return@runTestNoTimeSkipping
            TcpConnection
                .connect(
                    harnessHost(),
                    HarnessConfig.tlsValidPort,
                    (
                        TransportConfig.Default
                            .leaked()
                            .withNoDelay()
                            .withConnectTimeout(5.seconds)
                    ).withTls(TlsConfig.Default),
                ) {
                    val socket = this
                    assertTrue(socket.isOpen, "TLS handshake against harness-valid should succeed")
                }.orReturn { error("no connection: $it") }
        }

    /**
     * Full TLS request/response cycle against the valid cert. Replaces the
     * legacy `tlsTo{ExampleDotCom,Nginx,Httpbin,Google}` family — same intent
     * ("did TLS write+read end-to-end against a server with a real cert?"),
     * deterministic execution. Uses default cert validation (see class-level
     * KDoc for trust-store setup).
     */
    @Test
    fun tlsHarnessValidGetReturnsHttp() =
        runTestNoTimeSkipping {
            if (!isHarnessAvailable()) return@runTestNoTimeSkipping
            val prefix =
                TcpConnection
                    .connect(
                        harnessHost(),
                        HarnessConfig.tlsValidPort,
                        (
                            TransportConfig.Default
                                .leaked()
                                .withNoDelay()
                                .withConnectTimeout(5.seconds)
                        ).withTls(TlsConfig.Default),
                    ) {
                        val socket = this
                        val request =
                            "GET /get HTTP/1.1\r\nHost: ${harnessHost()}\r\nConnection: close\r\n\r\n"
                                .toReadBuffer()
                        socket.writeAvailable(request, 2.seconds)
                        val firstChunk = socket.readBuffer(5.seconds)
                        buildString {
                            repeat(minOf(5, firstChunk.remaining())) {
                                append(firstChunk.readByte().toInt().toChar())
                            }
                        }
                    }.orReturn { error("no connection: $it") }
            assertEquals("HTTP/", prefix, "valid-cert TLS GET must return an HTTP response")
        }

    // ── self-signed ───────────────────────────────────────────────────────────

    @Test
    fun tlsHarnessSelfSignedFailsWithDefault() =
        runTestNoTimeSkipping {
            if (!isHarnessAvailable()) return@runTestNoTimeSkipping
            assertTlsRefused(
                dialFailure(
                    harnessHost(),
                    HarnessConfig.tlsSelfSignedPort,
                    (
                        TransportConfig.Default
                            .leaked()
                            .withNoDelay()
                            .withConnectTimeout(5.seconds)
                    ).withTls(TlsConfig.Default),
                ),
            )
        }

    @Test
    fun tlsHarnessSelfSignedPassesWithInsecure() =
        runTestNoTimeSkipping {
            if (!isHarnessAvailable()) return@runTestNoTimeSkipping
            TcpConnection
                .connect(
                    harnessHost(),
                    HarnessConfig.tlsSelfSignedPort,
                    (
                        TransportConfig.Default
                            .leaked()
                            .withNoDelay()
                            .withConnectTimeout(5.seconds)
                    ).withTls(TlsConfig.Insecure),
                ) {
                    val socket = this
                    assertTrue(socket.isOpen, "TlsConfig.Insecure should accept the self-signed cert")
                }.orReturn { error("no connection: $it") }
        }

    // ── expired ───────────────────────────────────────────────────────────────

    @Test
    fun tlsHarnessExpiredFailsWithDefault() =
        runTestNoTimeSkipping {
            if (!isHarnessAvailable()) return@runTestNoTimeSkipping
            assertTlsRefused(
                dialFailure(
                    harnessHost(),
                    HarnessConfig.tlsExpiredPort,
                    (
                        TransportConfig.Default
                            .leaked()
                            .withNoDelay()
                            .withConnectTimeout(5.seconds)
                    ).withTls(TlsConfig.Default),
                ),
            )
        }

    @Test
    fun tlsHarnessExpiredPassesWithInsecure() =
        runTestNoTimeSkipping {
            if (!isHarnessAvailable()) return@runTestNoTimeSkipping
            TcpConnection
                .connect(
                    harnessHost(),
                    HarnessConfig.tlsExpiredPort,
                    (
                        TransportConfig.Default
                            .leaked()
                            .withNoDelay()
                            .withConnectTimeout(5.seconds)
                    ).withTls(TlsConfig.Insecure),
                ) {
                    val socket = this
                    assertTrue(socket.isOpen, "TlsConfig.Insecure should accept the expired cert")
                }.orReturn { error("no connection: $it") }
        }

    // ── wrong-host ────────────────────────────────────────────────────────────

    @Test
    fun tlsHarnessWrongHostFailsWithDefault() =
        runTestNoTimeSkipping {
            if (!isHarnessAvailable()) return@runTestNoTimeSkipping
            // Cert SAN is `other.test`; we connect with `127.0.0.1` → hostname mismatch.
            assertTlsRefused(
                dialFailure(
                    harnessHost(),
                    HarnessConfig.tlsWrongHostPort,
                    (
                        TransportConfig.Default
                            .leaked()
                            .withNoDelay()
                            .withConnectTimeout(5.seconds)
                    ).withTls(TlsConfig.Default),
                ),
            )
        }

    @Test
    fun tlsHarnessWrongHostPassesWithHostnameVerifyOff() =
        runTestNoTimeSkipping {
            if (!isHarnessAvailable()) return@runTestNoTimeSkipping
            // Turning off only hostname verification still requires the cert to chain to a
            // trusted CA. Even after CI's CA-injection makes the harness root trusted, a
            // hostname-verify-only relaxation API isn't exposed on SocketOptions today;
            // the full TlsConfig.Insecure preset is the only available knob for this scenario.
            TcpConnection
                .connect(
                    harnessHost(),
                    HarnessConfig.tlsWrongHostPort,
                    (
                        TransportConfig.Default
                            .leaked()
                            .withNoDelay()
                            .withConnectTimeout(5.seconds)
                    ).withTls(TlsConfig.Insecure),
                ) {
                    val socket = this
                    assertTrue(socket.isOpen, "TlsConfig.Insecure should accept the wrong-host cert")
                }.orReturn { error("no connection: $it") }
        }

    // ── untrusted-root ────────────────────────────────────────────────────────

    @Test
    fun tlsHarnessUntrustedRootFailsWithDefault() =
        runTestNoTimeSkipping {
            if (!isHarnessAvailable()) return@runTestNoTimeSkipping
            assertTlsRefused(
                dialFailure(
                    harnessHost(),
                    HarnessConfig.tlsUntrustedPort,
                    (
                        TransportConfig.Default
                            .leaked()
                            .withNoDelay()
                            .withConnectTimeout(5.seconds)
                    ).withTls(TlsConfig.Default),
                ),
            )
        }

    @Test
    fun tlsHarnessUntrustedRootPassesWithInsecure() =
        runTestNoTimeSkipping {
            if (!isHarnessAvailable()) return@runTestNoTimeSkipping
            TcpConnection
                .connect(
                    harnessHost(),
                    HarnessConfig.tlsUntrustedPort,
                    (
                        TransportConfig.Default
                            .leaked()
                            .withNoDelay()
                            .withConnectTimeout(5.seconds)
                    ).withTls(TlsConfig.Insecure),
                ) {
                    val socket = this
                    assertTrue(socket.isOpen, "TlsConfig.Insecure should accept the untrusted-root cert")
                }.orReturn { error("no connection: $it") }
        }
}
