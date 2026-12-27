package com.ditchoom.quic.quiche

import com.ditchoom.address.BindTo
import com.ditchoom.address.IpAddress
import com.ditchoom.address.LocalPort
import com.ditchoom.address.Port
import com.ditchoom.io.Clocks
import com.ditchoom.leakkit.leakedMemory
import com.ditchoom.quic.DatagramSupport
import com.ditchoom.quic.IdleTimeout
import com.ditchoom.quic.QuicOptions
import com.ditchoom.quic.QuicServe
import com.ditchoom.quic.QuicTlsConfig
import com.ditchoom.testkit.fixtures.pemIdentity
import com.ditchoom.testkit.flight.recordedBlocking
import com.ditchoom.testkit.walk.BuildRevision
import com.ditchoom.testshared.pathOf
import com.ditchoom.transport.tls.ApplicationProtocol
import com.ditchoom.transport.tls.CertificateCheck
import kotlinx.coroutines.Dispatchers
import kotlin.system.exitProcess
import kotlin.time.Duration.Companion.seconds

/**
 * Standalone QUIC echo server for Android instrumented tests + the
 * test-harness Docker container (test-harness/quic-echo/Dockerfile).
 *
 * Usage: QuicEchoTestServerKt <cert.crt> <cert.key> [port]
 *
 * Binds on the given port (**default 0 — an OS-assigned free port**), echoes
 * data back on each stream. Prints "READY port=<port>" with the *bound* port
 * to stdout when accepting connections. Runs until killed (SIGTERM/SIGINT).
 *
 * Callers must parse the port off the READY line rather than assume one: the
 * two-arg form no longer implies 4433. A fixed port is a machine-wide
 * singleton, so a server that outlives its run silently wedges the next one —
 * which is exactly what happened before this defaulted to 0.
 *
 * The optional third arg lets the harness container pin `14433` deliberately,
 * because docker publishes a fixed port and the compose file is the one place
 * where a constant is the contract.
 *
 * Before READY it prints a START line naming the commit the jar was built from and what the server
 * records (`qlog=off`, or the `QUIC_QLOG_DIR` directory and its budget), and writes the same line into
 * that directory's notes, so a pulled capture names the build that wrote it and a server that is
 * recording nothing says so in its first line.
 */
fun main(args: Array<String>) {
    require(args.size == 2 || args.size == 3) { "Usage: QuicEchoTestServer <cert.crt> <cert.key> [port]" }
    val certPath = args[0]
    val keyPath = args[1]

    // 0 = let the OS assign a free port. "The port is taken" is not a network condition worth
    // modelling — it is an artifact of choosing a constant, and a pinned port wedges the next run
    // whenever a previous server outlives it. The bound port is read back below and printed, so the
    // caller discovers it rather than assuming it. Never identify a socket by a bare constant.
    val requestedPort = if (args.size == 3) args[2].toInt() else 0
    val quicOptions =
        QuicOptions.Default
            .withApplicationProtocols(listOf(ApplicationProtocol("test")))
            .withCertificateCheck(CertificateCheck.Skipped)
            .withIdleTimeout((IdleTimeout.After.of(30.seconds) as IdleTimeout.After.Made.Ok).timeout)
            // Advertise RFC 9221 DATAGRAM support so datagram-enabled clients (incl.
            // the Apple group path, issue #109) can round-trip. Stream-only clients
            // are unaffected — this only advertises the transport parameter.
            .withDatagrams(DatagramSupport.Enabled())
            // The process is stopped with a signal.
            .withQlogWrittenThrough()
    val tlsConfig = QuicTlsConfig.of(pemIdentity(pathOf(certPath), pathOf(keyPath)))

    println(startLine(requestedPort))
    System.out.flush()

    val served =
        recordedBlocking(Dispatchers.IO) {
            serveQuicOnCore(
                BindTo.at(
                    IpAddress("::"),
                    (
                        if (requestedPort ==
                            0
                        ) {
                            LocalPort.Ephemeral
                        } else {
                            LocalPort.At(Port(requestedPort))
                        }
                    ),
                ),
                tlsConfig,
                quicOptions,
                memory = leakedMemory(),
            ) { listener ->
                // The listener's *bound* port, not what was asked for: with requestedPort = 0 the OS picks, and this is
                // the only place the choice becomes knowable. The caller parses it off this line, so the two sides
                // never share a hardcoded constant.
                println("READY port=${listener.port.number}")
                System.out.flush()
                listener.serve { echoConnection(this) }
            }
        }
    when (served) {
        is QuicServe.Serving -> Unit
        is QuicServe.NotServing -> {
            System.err.println("not serving: $served")
            exitProcess(1)
        }
    }
}

/**
 * The server's START line: the commit it was built from and what it records. When it records qlog,
 * the line also goes into the qlog directory's notes, so the capture itself names the build that
 * wrote it.
 */
internal fun startLine(requestedPort: Int): String {
    val revision = serverBuildRevision()
    return when (val dir = qlogDir()) {
        null -> "START ${revision.line} port=$requestedPort qlog=off"
        else -> {
            val directory = QlogEnvironment.directory(pathOf(dir), Clocks.System.wall)
            "START ${revision.line} port=$requestedPort qlog=${directory.path} ${directory.budget.line}".also {
                QlogEnvironment.appendNote(
                    pathOf(dir),
                    it,
                    Clocks.System.wall,
                )
            }
        }
    }
}

/** The commit stamped into this jar by `generateBuildStamp`; a run from the build's classes carries none. */
private fun serverBuildRevision(): BuildRevision =
    QlogEnvironment::class.java
        .getResourceAsStream("/build-revision.txt")
        ?.use { BuildRevision.parse(it.readBytes().decodeToString()) }
        ?: BuildRevision.Unknown(BuildRevision.UnknownRevision.NotPackaged)
