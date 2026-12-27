package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.freeIfNeeded
import com.ditchoom.buffer.pool.BufferPool
import com.ditchoom.buffer.readText
import com.ditchoom.buffer.writeText
import com.ditchoom.io.testkit.bufferOrNull
import com.ditchoom.quic.QuicConnectionEnd
import com.ditchoom.quic.QuicError
import com.ditchoom.quic.Tracing
import com.ditchoom.quic.quiche.NssKeyLog
import com.ditchoom.quic.quiche.TraceDecryption
import com.ditchoom.quic.quiche.core.demux.MutedIo
import com.ditchoom.quic.quiche.core.demux.Muting
import com.ditchoom.quic.quiche.core.demux.ResetKey
import com.ditchoom.quic.quiche.core.demux.ServerConfig
import com.ditchoom.quic.quiche.core.demux.loopbackV4
import com.ditchoom.quic.quiche.core.demux.withCoreEchoServer
import com.ditchoom.quic.quiche.core.testing.RealClock
import com.ditchoom.quic.quiche.core.testing.RealTime
import com.ditchoom.quic.quiche.hexToBytes
import com.ditchoom.quic.trace.QlogDeclaration
import com.ditchoom.quic.trace.QuicConnectionCapture
import com.ditchoom.quic.trace.QuicTraceCapture
import com.ditchoom.quic.trace.RecordingWrites
import com.ditchoom.quic.trace.TrafficSecretsLog
import com.ditchoom.testkit.flight.recordedBlocking
import com.ditchoom.testshared.pathOf
import com.ditchoom.testsuite.quic.skipOnMissingNativeLib
import com.ditchoom.trace.TraceEvent
import com.ditchoom.trace.TraceSink
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.filterIsInstance
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.job
import kotlinx.coroutines.withTimeout
import java.io.File
import java.nio.file.Files
import java.util.concurrent.ConcurrentLinkedQueue
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.test.fail
import kotlin.time.Duration.Companion.seconds

private val realClock = RealClock(RealTime.LoopbackSocket)

/**
 * A core connection leaves the TLS secrets that decrypt it where the `QUIC_KEYLOG_DIR` door names a directory, named by the
 * session at each end, and the key log opens every datagram its trace recorded. The named-file cases run on every platform
 * in [com.ditchoom.quic.quiche.core.edge.CoreKeyLogTests].
 */
class CoreTrafficSecretsLogTests {
    private class Recording : TraceSink {
        private val recorded = ConcurrentLinkedQueue<TraceEvent>()

        val events: List<TraceEvent> get() = recorded.toList()

        override fun emit(event: TraceEvent) {
            recorded.add(event)
        }
    }

    private class Echoed(
        val session: String,
        val reply: String,
    )

    /** One client connection to a core server that echoes [PAYLOAD]; both connections are freed when this returns. */
    private suspend fun echoOnce(capture: QuicConnectionCapture?): Echoed {
        val options =
            if (capture ==
                null
            ) {
                coreTestOptions
            } else {
                coreTestOptions.withTrace(
                    Tracing.Captured(
                        QuicTraceCapture
                            .minting({
                                capture
                            }, QlogDeclaration.NotBudgeted)
                            .withWrites(RecordingWrites.Through),
                    ),
                )
            }
        val accepted = CompletableDeferred<CoreConnection>()
        var session = ""
        var reply = ""
        withCoreEchoServer(realClock, onAccepted = { accepted.complete(it) }) { server ->
            val client = connectCore(realClock, server.port, options = options, loops = realClock.loops)
            session = client.connection.identity.session.hex
            reply = client.connection.echo()
            client.connection.close(QuicError.NoError)
            freed(client.connection)
        }
        freed(accepted.await())
        return Echoed(session, reply)
    }

    /** quiche flushes its files when it frees the connection, which the connection's scope ends after. */
    private suspend fun freed(connection: CoreConnection) = withTimeout(10.seconds) { connection.coroutineContext.job.join() }

    private fun newDirectory(): File = Files.createTempDirectory("core-keylog").toFile()

    private fun File.filesByName(): Map<String, String> = listFiles { f -> f.isFile }.orEmpty().associate { it.name to it.readText() }

    private val required =
        listOf("CLIENT_HANDSHAKE_TRAFFIC_SECRET", "SERVER_HANDSHAKE_TRAFFIC_SECRET", "CLIENT_TRAFFIC_SECRET_0", "SERVER_TRAFFIC_SECRET_0")

    @Test
    fun theEnvironmentDoorWritesBothEndsKeyLogsNamedBySessionAndTheyAgree() =
        recordedBlocking {
            skipOnMissingNativeLib(CoreTrafficSecretsLogTests::class) {
                val dir = newDirectory()
                val echo = withKeyLogDir(dir) { echoOnce(null) }
                assertEquals(PAYLOAD, echo.reply)
                val files = dir.filesByName()
                val client = files["quiche-client-${echo.session}.keys"] ?: fail("no client key log; the directory holds ${files.keys}")
                val server =
                    files.filterKeys { it.startsWith("quiche-server-") && it.endsWith(".keys") }.values.singleOrNull()
                        ?: fail("no single server key log; the directory holds ${files.keys}")
                val clientEntries = NssKeyLog.parse(client).filter { it.label in required }.toSet()
                val serverEntries = NssKeyLog.parse(server).filter { it.label in required }.toSet()
                assertEquals(required.toSet(), clientEntries.map { it.label }.toSet(), "client key log:\n$client")
                assertEquals(clientEntries, serverEntries, "both ends derive the same secrets:\nclient:\n$client\nserver:\n$server")
            }
        }

    /** The point of a key log: every datagram the trace recorded opens with the secrets in the file. */
    @Test
    fun theKeyLogDecryptsEveryPacketTheTraceRecorded() =
        recordedBlocking {
            skipOnMissingNativeLib(CoreTrafficSecretsLogTests::class) {
                val dir = newDirectory()
                val sink = Recording()
                val echo = echoOnce(QuicConnectionCapture(sink, trafficSecrets = TrafficSecretsLog.File(pathOf("$dir/conn-0001.keys"))))
                assertEquals(PAYLOAD, echo.reply)
                val keyLog = dir.filesByName()["conn-0001.keys"] ?: fail("no key log; the directory holds ${dir.filesByName().keys}")
                val secrets = NssKeyLog.parse(keyLog).associate { it.label to it.secret.hexToBytes() }
                val sent = sink.events.filterIsInstance<TraceEvent.DgramOut>().map { it.payloadHex.hexToBytes() }
                val received = sink.events.filterIsInstance<TraceEvent.DgramIn>().map { it.payloadHex.hexToBytes() }
                assertTrue(sent.isNotEmpty() && received.isNotEmpty(), "no datagrams recorded: ${sent.size} out, ${received.size} in")
                val report = TraceDecryption(sent, received, secrets, PAYLOAD).run()
                assertEquals(NssKeyLog.parse(keyLog).map { it.clientRandom }.toSet(), setOf(report.clientHelloRandom))
                assertTrue(report.failures.isEmpty(), "packets the key log did not open:\n${report.failures.joinToString("\n")}\n$report")
                for (space in listOf("Initial", "Handshake", "1-RTT")) {
                    assertTrue((report.opened["client $space"] ?: 0) > 0, "no client $space packet was opened: $report")
                    assertTrue((report.opened["server $space"] ?: 0) > 0, "no server $space packet was opened: $report")
                }
                assertTrue(
                    report.clientPlaintextHasPayload && report.serverPlaintextHasPayload,
                    "the payload is in both 1-RTT plaintexts: $report",
                )
            }
        }

    /**
     * A stateless reset is not a packet: no key opens it. When the server that issued the client's ids no longer holds the
     * connection, its reset ends the trace, and the key log still opens every packet while the reset is told apart by the
     * token the server issued (RFC 9000 §10.3.1). The first server goes without a word and a second, under the same reset
     * key, takes its address, so the reset arrives whatever the timing.
     */
    @OptIn(ExperimentalAtomicApi::class)
    @Test
    fun aStatelessResetInTheTraceIsToldApartFromAPacketTheKeyLogCannotOpen() =
        recordedBlocking {
            skipOnMissingNativeLib(CoreTrafficSecretsLogTests::class) {
                val dir = newDirectory()
                val sink = Recording()
                val capture = QuicConnectionCapture(sink, trafficSecrets = TrafficSecretsLog.File(pathOf("$dir/conn-0001.keys")))
                val options =
                    coreTestOptions.withTrace(
                        Tracing.Captured(
                            QuicTraceCapture
                                .minting({
                                    capture
                                }, QlogDeclaration.NotBudgeted)
                                .withWrites(RecordingWrites.Through),
                        ),
                    )
                val key = ResetKey.Shared.drawn()
                val muted = AtomicReference(Muting.Speaking)
                lateinit var client: CoreClient
                var port = 0
                withCoreEchoServer(realClock, config = ServerConfig(statelessReset = key, clocks = realClock.clocks), wrapIo = {
                    MutedIo(it, muted)
                }) { first ->
                    port = first.port
                    client = connectCore(realClock, first.port, options = options, loops = realClock.loops)
                    assertEquals(PAYLOAD, client.connection.echo())
                    muted.store(Muting.Muted)
                }
                withCoreEchoServer(
                    realClock,
                    config = ServerConfig(statelessReset = key, clocks = realClock.clocks),
                    bind = loopbackV4(port),
                ) {
                    client.connection.write(PAYLOAD)
                    val closed =
                        withTimeout(10.seconds) {
                            client.connection.state
                                .filterIsInstance<ConnectionPhase.Closed>()
                                .first()
                        }
                    assertEquals<QuicConnectionEnd>(QuicConnectionEnd.Network.Unexplained, closed.end, "the reset ended the client")
                    freed(client.connection)
                }
                val keyLog = dir.filesByName()["conn-0001.keys"] ?: fail("no key log; the directory holds ${dir.filesByName().keys}")
                val secrets = NssKeyLog.parse(keyLog).associate { it.label to it.secret.hexToBytes() }
                val sent = sink.events.filterIsInstance<TraceEvent.DgramOut>().map { it.payloadHex.hexToBytes() }
                val received = sink.events.filterIsInstance<TraceEvent.DgramIn>().map { it.payloadHex.hexToBytes() }
                val report = TraceDecryption(sent, received, secrets, PAYLOAD).run()
                assertTrue(report.failures.isEmpty(), "packets the key log did not open:\n${report.failures.joinToString("\n")}\n$report")
                assertTrue(report.statelessResets > 0, "the reset that ended the client is in the trace: $report")
            }
        }

    private suspend fun CoreConnection.write(text: String) {
        val out = BufferPool.io.allocate(text.length.bytes)
        out.writeText(text)
        out.resetForRead()
        openStream().writeAvailableAndFree(out, 10.seconds)
    }

    private suspend fun CoreConnection.echo(): String {
        val stream = openStream()
        val out = BufferFactory.Default.allocate(PAYLOAD.length.bytes)
        out.writeText(PAYLOAD)
        out.resetForRead()
        stream.writeAvailable(out, 10.seconds)
        val back = stream.read(10.seconds)
        val backBytes = back.bufferOrNull() ?: fail("no echo: $back")
        return backBytes.readText(backBytes.remaining()).also { backBytes.freeIfNeeded() }
    }

    /** The JVM's `QUIC_KEYLOG_DIR` seam: a process cannot set its own environment, the property is read first. */
    private inline fun <T> withKeyLogDir(
        dir: File,
        block: () -> T,
    ): T {
        val previous = System.getProperty(KEYLOG_DIR_PROPERTY)
        System.setProperty(KEYLOG_DIR_PROPERTY, dir.absolutePath)
        try {
            return block()
        } finally {
            if (previous == null) System.clearProperty(KEYLOG_DIR_PROPERTY) else System.setProperty(KEYLOG_DIR_PROPERTY, previous)
        }
    }

    private companion object {
        const val PAYLOAD = "decrypt me offline"
        const val KEYLOG_DIR_PROPERTY = "quic.keylog.dir"
    }
}
