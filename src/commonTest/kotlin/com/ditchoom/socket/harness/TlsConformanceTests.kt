package com.ditchoom.socket.harness

import com.ditchoom.buffer.Charset
import com.ditchoom.buffer.toReadBuffer
import com.ditchoom.data.readBuffer
import com.ditchoom.socket.ClientSocket
import com.ditchoom.socket.SSLSocketException
import com.ditchoom.socket.TlsConfig
import com.ditchoom.socket.TransportConfig
import com.ditchoom.socket.connectTls
import com.ditchoom.socket.harnessHost
import com.ditchoom.socket.isHarnessAvailable
import com.ditchoom.socket.runTestNoTimeSkipping
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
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
            ClientSocket.connectTls(
                port = HarnessConfig.tlsValidPort,
                hostname = harnessHost(),
                tls = TlsConfig.Default,
                config = TransportConfig.LOW_LATENCY.copy(connectTimeout = 5.seconds),
            ) { socket ->
                assertTrue(socket.isOpen, "TLS handshake against harness-valid should succeed")
            }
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
                ClientSocket.connectTls(
                    port = HarnessConfig.tlsValidPort,
                    hostname = harnessHost(),
                    tls = TlsConfig.Default,
                    config = TransportConfig.LOW_LATENCY.copy(connectTimeout = 5.seconds),
                ) { socket ->
                    val request =
                        "GET /get HTTP/1.1\r\nHost: ${harnessHost()}\r\nConnection: close\r\n\r\n"
                            .toReadBuffer(Charset.UTF8)
                    socket.write(request, 2.seconds)
                    val firstChunk = socket.readBuffer(5.seconds)
                    buildString {
                        repeat(minOf(5, firstChunk.remaining())) {
                            append(firstChunk.readByte().toInt().toChar())
                        }
                    }
                }
            assertEquals("HTTP/", prefix, "valid-cert TLS GET must return an HTTP response")
        }

    // ── self-signed ───────────────────────────────────────────────────────────

    @Test
    fun tlsHarnessSelfSignedFailsWithDefault() =
        runTestNoTimeSkipping {
            if (!isHarnessAvailable()) return@runTestNoTimeSkipping
            assertFailsWith<SSLSocketException> {
                ClientSocket.connectTls(
                    port = HarnessConfig.tlsSelfSignedPort,
                    hostname = harnessHost(),
                    tls = TlsConfig.Default,
                    config = TransportConfig.LOW_LATENCY.copy(connectTimeout = 5.seconds),
                ) { /* handshake must throw before lambda runs */ }
            }
        }

    @Test
    fun tlsHarnessSelfSignedPassesWithInsecure() =
        runTestNoTimeSkipping {
            if (!isHarnessAvailable()) return@runTestNoTimeSkipping
            ClientSocket.connectTls(
                port = HarnessConfig.tlsSelfSignedPort,
                hostname = harnessHost(),
                tls = TlsConfig.Insecure,
                config = TransportConfig.LOW_LATENCY.copy(connectTimeout = 5.seconds),
            ) { socket ->
                assertTrue(socket.isOpen, "TlsConfig.Insecure should accept the self-signed cert")
            }
        }

    // ── expired ───────────────────────────────────────────────────────────────

    @Test
    fun tlsHarnessExpiredFailsWithDefault() =
        runTestNoTimeSkipping {
            if (!isHarnessAvailable()) return@runTestNoTimeSkipping
            assertFailsWith<SSLSocketException> {
                ClientSocket.connectTls(
                    port = HarnessConfig.tlsExpiredPort,
                    hostname = harnessHost(),
                    tls = TlsConfig.Default,
                    config = TransportConfig.LOW_LATENCY.copy(connectTimeout = 5.seconds),
                ) { /* handshake must throw before lambda runs */ }
            }
        }

    @Test
    fun tlsHarnessExpiredPassesWithInsecure() =
        runTestNoTimeSkipping {
            if (!isHarnessAvailable()) return@runTestNoTimeSkipping
            ClientSocket.connectTls(
                port = HarnessConfig.tlsExpiredPort,
                hostname = harnessHost(),
                tls = TlsConfig.Insecure,
                config = TransportConfig.LOW_LATENCY.copy(connectTimeout = 5.seconds),
            ) { socket ->
                assertTrue(socket.isOpen, "TlsConfig.Insecure should accept the expired cert")
            }
        }

    // ── wrong-host ────────────────────────────────────────────────────────────

    @Test
    fun tlsHarnessWrongHostFailsWithDefault() =
        runTestNoTimeSkipping {
            if (!isHarnessAvailable()) return@runTestNoTimeSkipping
            // Cert SAN is `other.test`; we connect with `127.0.0.1` → hostname mismatch.
            assertFailsWith<SSLSocketException> {
                ClientSocket.connectTls(
                    port = HarnessConfig.tlsWrongHostPort,
                    hostname = harnessHost(),
                    tls = TlsConfig.Default,
                    config = TransportConfig.LOW_LATENCY.copy(connectTimeout = 5.seconds),
                ) { /* handshake must throw before lambda runs */ }
            }
        }

    @Test
    fun tlsHarnessWrongHostPassesWithHostnameVerifyOff() =
        runTestNoTimeSkipping {
            if (!isHarnessAvailable()) return@runTestNoTimeSkipping
            // Turning off only hostname verification still requires the cert to chain to a
            // trusted CA. Even after CI's CA-injection makes the harness root trusted, a
            // hostname-verify-only relaxation API isn't exposed on SocketOptions today;
            // the full TlsConfig.Insecure preset is the only available knob for this scenario.
            ClientSocket.connectTls(
                port = HarnessConfig.tlsWrongHostPort,
                hostname = harnessHost(),
                tls = TlsConfig.Insecure,
                config = TransportConfig.LOW_LATENCY.copy(connectTimeout = 5.seconds),
            ) { socket ->
                assertTrue(socket.isOpen, "TlsConfig.Insecure should accept the wrong-host cert")
            }
        }

    // ── untrusted-root ────────────────────────────────────────────────────────

    @Test
    fun tlsHarnessUntrustedRootFailsWithDefault() =
        runTestNoTimeSkipping {
            if (!isHarnessAvailable()) return@runTestNoTimeSkipping
            assertFailsWith<SSLSocketException> {
                ClientSocket.connectTls(
                    port = HarnessConfig.tlsUntrustedPort,
                    hostname = harnessHost(),
                    tls = TlsConfig.Default,
                    config = TransportConfig.LOW_LATENCY.copy(connectTimeout = 5.seconds),
                ) { /* handshake must throw before lambda runs */ }
            }
        }

    @Test
    fun tlsHarnessUntrustedRootPassesWithInsecure() =
        runTestNoTimeSkipping {
            if (!isHarnessAvailable()) return@runTestNoTimeSkipping
            ClientSocket.connectTls(
                port = HarnessConfig.tlsUntrustedPort,
                hostname = harnessHost(),
                tls = TlsConfig.Insecure,
                config = TransportConfig.LOW_LATENCY.copy(connectTimeout = 5.seconds),
            ) { socket ->
                assertTrue(socket.isOpen, "TlsConfig.Insecure should accept the untrusted-root cert")
            }
        }
}
