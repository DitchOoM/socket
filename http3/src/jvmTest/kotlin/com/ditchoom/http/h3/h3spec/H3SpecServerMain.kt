@file:JvmName("H3SpecServerMain")

package com.ditchoom.http.h3.h3spec

import com.ditchoom.address.BindTo
import com.ditchoom.address.Port
import com.ditchoom.buffer.bytes
import com.ditchoom.http.Authority
import com.ditchoom.http.Method
import com.ditchoom.http.Origin
import com.ditchoom.http.RequestTarget
import com.ditchoom.http.Status
import com.ditchoom.http.h3.client.Http3Request
import com.ditchoom.http.h3.client.connectHttp3
import com.ditchoom.http.h3.h3Head
import com.ditchoom.http.h3.server.Http3ServerOptions
import com.ditchoom.http.h3.server.bindHttp3
import com.ditchoom.outcome.getOrElse
import com.ditchoom.quic.QuicClientOptions
import com.ditchoom.quic.QuicServerOptions
import com.ditchoom.quic.QuicTlsConfig
import com.ditchoom.quic.Tracing
import com.ditchoom.quic.quiche.Quiche
import com.ditchoom.quic.trace.QlogDeclaration
import com.ditchoom.quic.trace.QuicConnectionCapture
import com.ditchoom.quic.trace.QuicTraceCapture
import com.ditchoom.quic.trust.QuicCertificateCheck
import com.ditchoom.testkit.fixtures.pemIdentity
import com.ditchoom.testkit.flight.recordedBlocking
import com.ditchoom.testshared.pathOf
import com.ditchoom.trace.TraceSink
import kotlinx.coroutines.awaitCancellation
import java.io.File
import java.util.concurrent.atomic.AtomicInteger

/**
 * A standalone HTTP/3 server that boots the PRODUCTION [bindHttp3] for the external **h3spec**
 * conformance client (github.com/kazu-yamamoto/h3spec) to probe. h3spec sends fixed malformed / edge
 * HTTP/3 and asserts the server closes the connection with the RFC 9114 §8.1 error code the spec
 * mandates — the external proof of the Phase-0 / STEP-1 typed [com.ditchoom.http.h3.Http3Violation]
 * enforcement (control-stream framing, SETTINGS rules, reserved-HTTP2 frames, request framing).
 *
 * Launched by the Gradle `:http3:h3specServer` task (which puts the quiche native lib on the
 * classpath so the QUIC transport links), or by `http3/h3spec/run-h3spec.sh`, which starts this,
 * runs h3spec against it, and tears it down. Configured purely by env so no args plumbing is needed:
 *
 *  - `H3SPEC_PORT`           UDP port to bind (default 4433; 0 = ephemeral, printed in the ready line).
 *  - `H3SPEC_CERT`           PEM certificate-chain path (default `testcerts/cert.crt`, relative to the
 *                            module dir, which the Gradle task sets as the working dir).
 *  - `H3SPEC_KEY`            PEM private-key path (default `testcerts/cert.key`).
 *  - `H3SPEC_QPACK_CAPACITY` server QPACK dynamic-table capacity (default 0 = static QPACK, always legal).
 *  - `H3SPEC_TRACE_DIR`      when set, one trace file per accepted connection (`server-0001.trace`, in accept order): every
 *                            datagram in and out with its time, the state changes and the close error. A failed h3spec case
 *                            is then decided by reading its connection's file, not by running the case again.
 *                            `server-0001.trace` is the server's own warm-up request (below); h3spec's cases start at 0002.
 *
 * Before it prints the ready line the server answers one real HTTP/3 request from a client in this same process ([warmUp]).
 * h3spec gives every case 2 s from its own start, connection included, and the first connection to a fresh JVM waits for class
 * loading and the native libraries (870 ms to the first answer on a CI runner). Conformance is what the suite measures, not
 * a cold start.
 *
 * The process serves until killed: [awaitCancellation] never returns, and the runner SIGTERMs it after
 * h3spec finishes. The `h3spec server ready on udp/<port>` line (flushed) is the runner's readiness gate.
 */
fun main() {
    val requestedPort = System.getenv("H3SPEC_PORT")?.toIntOrNull() ?: 4433
    val certPath = System.getenv("H3SPEC_CERT") ?: "testcerts/cert.crt"
    val keyPath = System.getenv("H3SPEC_KEY") ?: "testcerts/cert.key"
    val qpackCapacity = System.getenv("H3SPEC_QPACK_CAPACITY")?.toLongOrNull() ?: 0L

    val traceDir = System.getenv("H3SPEC_TRACE_DIR").orEmpty()
    recordedBlocking {
        bindHttp3(
            Quiche,
            at = if (requestedPort == 0) BindTo.Ephemeral else BindTo.anyAddress(Port(requestedPort)),
            tls = QuicTlsConfig.of(pemIdentity(pathOf(certPath), pathOf(keyPath))),
            quicOptions = if (traceDir.isEmpty()) QuicServerOptions.Default else tracedTo(File(traceDir).apply { mkdirs() }),
            options = Http3ServerOptions.Default.withQpackCapacity(qpackCapacity.bytes),
            // h3spec exercises framing / control-stream / error-path behaviour, not body content, so a
            // minimal always-legal 200 (HEADERS + FIN) is the right baseline for its valid-request cases.
            onRequest = { respond(h3Head(Status(200))) },
        ) {
            warmUp(port.number)
            // Readiness marker the runner greps for before launching h3spec (port resolves an ephemeral bind).
            println("h3spec server ready on udp/$port")
            System.out.flush()
            awaitCancellation()
        }
    }
}

/** One GET over a real connection to this process's own server on [port]; anything but a 200 ends the process before the ready line. */
private suspend fun warmUp(port: Int) {
    val status =
        connectHttp3(
            Quiche,
            Origin.Https("localhost", port),
            // The server presents the self-signed test certificate, which h3spec does not check either (`-n`).
            QuicClientOptions.Default.withCertificateCheck(QuicCertificateCheck.Skipped),
        ) {
            val response = request(Http3Request(Method.Get, Authority("localhost"), RequestTarget("/")))
            try {
                response.status
            } finally {
                response.close()
            }
        }.getOrElse { error("the h3spec server's own first request did not connect: $it") }
    check(status == Status(200)) { "the h3spec server answered its own first request with $status" }
}

/** [QuicServerOptions.Default] recording each accepted connection onto its own `server-NNNN.trace` file in [directory]. */
private fun tracedTo(directory: File): QuicServerOptions {
    val sequence = AtomicInteger()
    val capture =
        QuicTraceCapture.minting({
            val out = directory.resolve("server-${sequence.incrementAndGet().toString().padStart(4, '0')}.trace").bufferedWriter()
            // One event at a time, in recording order (QuicTraceCapture.captureFor). Flushed per line: the file must be whole
            // when the lane stops this process, and a connection's few hundred lines cost nothing.
            QuicConnectionCapture(
                TraceSink { event ->
                    out.write(event.toString())
                    out.newLine()
                    out.flush()
                },
            )
        }, QlogDeclaration.NotBudgeted)
    return QuicServerOptions.Default.withTrace(Tracing.Captured(capture))
}
