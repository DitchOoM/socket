package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.quic.QuicError
import com.ditchoom.quic.Tracing
import com.ditchoom.quic.quiche.NssKeyLog
import com.ditchoom.quic.quiche.core.demux.withCoreEchoServer
import com.ditchoom.quic.quiche.core.testing.RealClock
import com.ditchoom.quic.quiche.core.testing.RealTime
import com.ditchoom.quic.quiche.core.testing.filesByName
import com.ditchoom.quic.quiche.core.testing.qlogInThisBuild
import com.ditchoom.quic.quiche.core.testing.scratchDirectory
import com.ditchoom.quic.trace.QlogDeclaration
import com.ditchoom.quic.trace.QlogTarget
import com.ditchoom.quic.trace.QuicConnectionCapture
import com.ditchoom.quic.trace.QuicTraceCapture
import com.ditchoom.quic.trace.RecordingWrites
import com.ditchoom.quic.trace.TrafficSecretsLog
import com.ditchoom.testkit.flight.recordedBlocking
import com.ditchoom.testshared.pathOf
import com.ditchoom.trace.TraceEvent
import com.ditchoom.trace.TraceSink
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.job
import kotlinx.coroutines.withTimeout
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.test.fail
import kotlin.time.Duration.Companion.seconds

private val realClock = RealClock(RealTime.LoopbackSocket)

/**
 * A core connection whose capture names a [TrafficSecretsLog.File] leaves the TLS secrets that decrypt it there, in the NSS
 * key log format Wireshark reads; one that names none leaves nothing, and one whose file cannot be opened carries on and
 * says so in its trace.
 *
 * Every backend binds `quiche_conn_set_keylog_path` and `quiche_config_log_keys` separately (JNI shim, FFM, two cinterops),
 * so these run on each. The JVM-only suite beside them reads the environment door and decrypts the recorded datagrams.
 */
@OptIn(ExperimentalAtomicApi::class)
class CoreKeyLogTests {
    private class Recording : TraceSink {
        private val recorded = AtomicReference(emptyList<TraceEvent>())

        val events: List<TraceEvent> get() = recorded.load()

        override fun emit(event: TraceEvent) {
            while (true) {
                val current = recorded.load()
                if (recorded.compareAndSet(current, current + event)) return
            }
        }
    }

    /** One client connection to a core server that echoes [PAYLOAD]; both connections are freed when this returns. */
    private suspend fun echoOnce(capture: QuicConnectionCapture): String {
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
        val accepted = CompletableDeferred<CoreConnection>()
        var reply = ""
        withCoreEchoServer(realClock, onAccepted = { accepted.complete(it) }) { server ->
            val client = connectCore(realClock, server.port, options = options, loops = realClock.loops)
            reply = echoOver(client.connection.openStream(), PAYLOAD.encodeToByteArray()).decodeToString()
            client.connection.close(QuicError.NoError)
            freed(client.connection)
        }
        freed(accepted.await())
        return reply
    }

    /** quiche flushes its files when it frees the connection, which the connection's scope ends after. */
    private suspend fun freed(connection: CoreConnection) = withTimeout(10.seconds) { connection.coroutineContext.job.join() }

    private val required =
        listOf("CLIENT_HANDSHAKE_TRAFFIC_SECRET", "SERVER_HANDSHAKE_TRAFFIC_SECRET", "CLIENT_TRAFFIC_SECRET_0", "SERVER_TRAFFIC_SECRET_0")

    @Test
    fun aNamedTrafficSecretsLogHoldsTheConnectionsTlsSecretsInNssFormat() =
        recordedBlocking {
            val dir = scratchDirectory("core-keylog")
            val sink = Recording()
            assertEquals(
                PAYLOAD,
                echoOnce(QuicConnectionCapture(sink, trafficSecrets = TrafficSecretsLog.File(pathOf("$dir/conn-0001.keys")))),
            )
            val keyLog = filesByName(dir)["conn-0001.keys"] ?: fail("no key log; the directory holds ${filesByName(dir).keys}")
            val entries = NssKeyLog.parse(keyLog)
            assertTrue(entries.map { it.label }.containsAll(required), "key log carries ${entries.map { it.label }}:\n$keyLog")
            assertEquals(1, entries.map { it.clientRandom }.toSet().size, "one client random:\n$keyLog")
            assertTrue(sink.events.none { it is TraceEvent.TrafficSecretsRefused }, "an opened key log is not refused")
        }

    /**
     * A process that ends while a connection is open (the interop runner stops the server so) must leave the secrets the
     * captures need: quiche writes the key log through a buffer it empties when full or when the connection is freed, which
     * left the file empty. Every secret is on disk as it is derived.
     */
    @Test
    fun aLiveConnectionsKeyLogHoldsItsSecretsBeforeItIsFreed() =
        recordedBlocking {
            val dir = scratchDirectory("core-keylog")
            val options =
                coreTestOptions.withTrace(
                    Tracing.Captured(
                        QuicTraceCapture.minting(
                            { QuicConnectionCapture(Recording(), trafficSecrets = TrafficSecretsLog.File(pathOf("$dir/conn-0001.keys"))) },
                            QlogDeclaration.NotBudgeted,
                        ),
                    ),
                )
            withCoreEchoServer(realClock) { server ->
                val client = connectCore(realClock, server.port, options = options, loops = realClock.loops)
                assertEquals(PAYLOAD, echoOver(client.connection.openStream(), PAYLOAD.encodeToByteArray()).decodeToString())
                val keyLog = filesByName(dir)["conn-0001.keys"] ?: fail("no key log; the directory holds ${filesByName(dir).keys}")
                val labels = NssKeyLog.parse(keyLog).map { it.label }
                assertTrue(labels.containsAll(required), "the open connection's key log carries $labels:\n$keyLog")
                client.connection.close(QuicError.NoError)
                freed(client.connection)
            }
        }

    @Test
    fun noTrafficSecretsAreWrittenUnlessAFileIsNamed() =
        recordedBlocking {
            val dir = scratchDirectory("core-keylog")
            val capture = QuicConnectionCapture(Recording(), qlog = QlogTarget.File(pathOf("$dir/conn-0001.sqlog")))
            assertEquals(TrafficSecretsLog.Off, capture.trafficSecrets)
            assertEquals(PAYLOAD, echoOnce(capture))
            val files = filesByName(dir)
            // The qlog this capture names is written only by an engine built with qlog (the shipped one has none).
            assertEquals(if (qlogInThisBuild()) setOf("conn-0001.sqlog") else emptySet(), files.keys)
            assertTrue(files.values.none { body -> required.any { it in body } }, "no file may carry TLS secrets: ${files.keys}")
        }

    @Test
    fun aKeyLogThatCannotBeOpenedIsReportedInTheTraceAndTheConnectionCarriesOn() =
        recordedBlocking {
            val path = "${scratchDirectory("core-keylog")}/no-such-directory/conn-0001.keys"
            val sink = Recording()
            val reply = echoOnce(QuicConnectionCapture(sink, trafficSecrets = TrafficSecretsLog.File(pathOf(path))))
            assertEquals(PAYLOAD, reply, "a key log that cannot be opened must never cost the connection")
            assertEquals(listOf(path), sink.events.filterIsInstance<TraceEvent.TrafficSecretsRefused>().map { it.path.text })
        }

    private companion object {
        const val PAYLOAD = "decrypt me offline"
    }
}
