@file:JvmName("H3SpecServerMain")

package com.ditchoom.http.h3.h3spec

import com.ditchoom.http.h3.h3Head
import com.ditchoom.address.BindTo
import com.ditchoom.address.Port
import com.ditchoom.buffer.bytes
import com.ditchoom.http.Status
import com.ditchoom.http.h3.server.Http3ServerOptions
import com.ditchoom.http.h3.server.bindHttp3
import com.ditchoom.quic.QuicOptions
import com.ditchoom.quic.QuicTlsConfig
import com.ditchoom.quic.Tracing
import com.ditchoom.quic.quiche.Quiche
import com.ditchoom.quic.trace.QlogDeclaration
import com.ditchoom.quic.trace.QuicConnectionCapture
import com.ditchoom.quic.trace.QuicTraceCapture
import com.ditchoom.testkit.flight.recordedBlocking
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
            tls = QuicTlsConfig.of(certPath, keyPath),
            quicOptions = if (traceDir.isEmpty()) QuicOptions.Default else tracedTo(File(traceDir).apply { mkdirs() }),
            options = Http3ServerOptions.Default.withQpackCapacity(qpackCapacity.bytes),
            // h3spec exercises framing / control-stream / error-path behaviour, not body content, so a
            // minimal always-legal 200 (HEADERS + FIN) is the right baseline for its valid-request cases.
            onRequest = { respond(h3Head(Status(200))) },
        ) {
            // Readiness marker the runner greps for before launching h3spec (port resolves an ephemeral bind).
            println("h3spec server ready on udp/$port")
            System.out.flush()
            awaitCancellation()
        }
    }
}

/** [QuicOptions.Default] recording each accepted connection onto its own `server-NNNN.trace` file in [directory]. */
private fun tracedTo(directory: File): QuicOptions {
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
    return QuicOptions.Default.withTrace(Tracing.Captured(capture))
}
