package com.ditchoom.quic.quiche.release

import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.freeIfNeeded
import com.ditchoom.buffer.pool.BufferPool
import com.ditchoom.io.testkit.bufferOrNull
import com.ditchoom.quic.QuicError
import com.ditchoom.quic.Tracing
import com.ditchoom.quic.quiche.core.demux.AddressValidation
import com.ditchoom.quic.quiche.core.demux.ServerConfig
import com.ditchoom.quic.quiche.core.demux.withCoreEchoServer
import com.ditchoom.quic.quiche.core.edge.connectCore
import com.ditchoom.quic.quiche.core.edge.coreTestOptions
import com.ditchoom.quic.quiche.core.edge.openStream
import com.ditchoom.quic.quiche.core.testing.RealClock
import com.ditchoom.quic.quiche.core.testing.RealTime
import com.ditchoom.quic.quiche.core.testing.qlogsWritten
import com.ditchoom.quic.quiche.core.udp.DatagramBatchIo
import com.ditchoom.quic.quiche.core.udp.SendBatch
import com.ditchoom.quic.quiche.core.udp.SendBatchResult
import com.ditchoom.quic.trace.QlogDeclaration
import com.ditchoom.quic.trace.QlogTarget
import com.ditchoom.quic.trace.QuicConnectionCapture
import com.ditchoom.quic.trace.QuicTraceCapture
import com.ditchoom.quic.trace.TrafficSecretsLog
import com.ditchoom.testkit.flight.recordedBlocking
import com.ditchoom.testshared.pathOf
import com.ditchoom.trace.TraceSink
import kotlinx.coroutines.job
import kotlinx.coroutines.withTimeout
import java.io.File
import java.nio.file.Files
import java.util.concurrent.ConcurrentLinkedQueue
import kotlin.test.assertTrue
import kotlin.test.fail
import kotlin.time.Duration.Companion.seconds

private val realClock = RealClock(RealTime.Measurement)

/**
 * What one handshake drew that must never repeat: read off the wire a core client and a core server put on
 * loopback (through the same I/O decorator hook a test taps), the client's TLS key log and the client's qlog.
 * Run as a process of its own by [ReleaseEntropyBehaviourTests], so two runs share no generator state.
 *
 * One line per value, `<kind> <hex>`, between [BEGIN] and [END]; a connection's lines follow its `connection <n>`.
 */
internal object EntropyProbe {
    const val BEGIN = "entropy-probe-begin"
    const val END = "entropy-probe-end"
    const val CONNECTIONS = 2

    /** Every kind a connection must report at least once. */
    val KINDS =
        listOf(
            "first-initial",
            "client-first-dcid",
            "client-scid",
            "retry-token",
            "retry-scid",
            "server-scid",
            "client-random",
            "handshake-secret",
            "spare-id",
            "reset-token",
        )

    @JvmStatic
    fun main(args: Array<String>) {
        val lines = ArrayList<String>()
        repeat(CONNECTIONS) { n ->
            lines += "connection $n"
            lines += connection()
        }
        println(BEGIN)
        lines.forEach(::println)
        println(END)
    }

    /** One handshake behind a Retry, an echo so the server's spare ids arrive, and what it left behind. */
    private fun connection(): List<String> =
        recordedBlocking {
            val dir = Files.createTempDirectory("entropy-probe").toFile()
            val qlog = File(dir, "client.sqlog")
            val keys = File(dir, "client.keys")
            val capture =
                QuicTraceCapture.minting({
                    QuicConnectionCapture(
                        sink = TraceSink { },
                        qlog = QlogTarget.File(pathOf(qlog.absolutePath)),
                        trafficSecrets = TrafficSecretsLog.File(pathOf(keys.absolutePath)),
                    )
                }, QlogDeclaration.NotBudgeted)
            val fromClient = ConcurrentLinkedQueue<ByteArray>()
            val fromServer = ConcurrentLinkedQueue<ByteArray>()
            withCoreEchoServer(
                realClock,
                config = ServerConfig(addressValidation = AddressValidation.Retry(), clocks = realClock.clocks),
                wrapIo = { SendTap(it, fromServer) },
            ) { server ->
                val client =
                    connectCore(
                        realClock,
                        server.port,
                        options = coreTestOptions.withTrace(Tracing.Captured(capture)),
                        wrapIo = { SendTap(it, fromClient) },
                        loops = realClock.loops,
                    )
                val stream = client.connection.openStream()
                val payload = BufferPool.io.allocate(PAYLOAD.bytes).apply { repeat(PAYLOAD) { writeByte(7) } }
                payload.resetForRead()
                stream.writeAvailable(payload, 10.seconds)
                val back = stream.read(10.seconds)
                val backBytes = back.bufferOrNull() ?: fail("no echo: $back")
                backBytes.freeIfNeeded()
                client.connection.close(QuicError.NoError)
                // The connection logs no more once it is freed, which its scope ends after.
                withTimeout(10.seconds) {
                    client.connection.coroutineContext.job
                        .join()
                }
            }
            qlogsWritten()
            wire(fromClient.toList(), fromServer.toList()) + keyLog(keys) + newConnectionIds(qlog)
        }

    private fun wire(
        fromClient: List<ByteArray>,
        fromServer: List<ByteArray>,
    ): List<String> {
        val first = LongHeader.of(fromClient.first())
        val retry = fromServer.map(LongHeader::of).first { it.type == LongHeader.RETRY }
        val serverInitial = fromServer.map(LongHeader::of).first { it.type == LongHeader.INITIAL }
        return listOf(
            "first-initial ${hex(first.datagram)}",
            "client-first-dcid ${hex(first.dcid)}",
            "client-scid ${hex(first.scid)}",
            // A Retry is its header, the token, and a 16-byte integrity tag (RFC 9000 section 17.2.5).
            "retry-token ${hex(retry.datagram.copyOfRange(retry.afterIds, retry.datagram.size - RETRY_TAG))}",
            "retry-scid ${hex(retry.scid)}",
            "server-scid ${hex(serverInitial.scid)}",
        )
    }

    /** `<label> <client random> <secret>` lines, the format BoringSSL writes (NSS key log). */
    private fun keyLog(keys: File): List<String> =
        keys.readLines().map { it.split(' ') }.filter { it.size == 3 && it[0] == "CLIENT_HANDSHAKE_TRAFFIC_SECRET" }.flatMap {
            listOf("client-random ${it[1]}", "handshake-secret ${it[2]}")
        }

    /** The ids and stateless-reset tokens of every NEW_CONNECTION_ID frame the client sent or received. */
    private fun newConnectionIds(qlog: File): List<String> {
        val text = qlog.readText()
        assertTrue("\"frame_type\":\"connection_close\"" in text, "$qlog holds the close, its last record")
        val ids = Regex("\"frame_type\":\"new_connection_id\"[^}]*?\"connection_id\":\"([0-9a-f]+)\"").findAll(text)
        val tokens = Regex("\"frame_type\":\"new_connection_id\"[^}]*?\"stateless_reset_token\":\"([0-9a-f]+)\"").findAll(text)
        return ids.map { "spare-id ${it.groupValues[1]}" }.toList() + tokens.map { "reset-token ${it.groupValues[1]}" }.toList()
    }

    private fun hex(bytes: ByteArray): String = bytes.joinToString("") { "%02x".format(it) }

    /** A long-header packet at the start of a datagram: its type, both ids, and where the ids end. */
    private class LongHeader(
        val datagram: ByteArray,
        val type: Int,
        val dcid: ByteArray,
        val scid: ByteArray,
        val afterIds: Int,
    ) {
        companion object {
            const val INITIAL = 0
            const val RETRY = 3
            const val SHORT = -1

            fun of(datagram: ByteArray): LongHeader {
                val first = datagram[0].toInt() and 0xFF
                if (first and 0x80 == 0) return LongHeader(datagram, SHORT, ByteArray(0), ByteArray(0), 0)
                val dcidLength = datagram[VERSION_END].toInt() and 0xFF
                val dcidEnd = VERSION_END + 1 + dcidLength
                val scidLength = datagram[dcidEnd].toInt() and 0xFF
                val scidEnd = dcidEnd + 1 + scidLength
                return LongHeader(
                    datagram,
                    (first shr 4) and 0x03,
                    datagram.copyOfRange(VERSION_END + 1, dcidEnd),
                    datagram.copyOfRange(dcidEnd + 1, scidEnd),
                    scidEnd,
                )
            }
        }
    }

    /** Copies every datagram [io] is asked to send into [sent], then sends it. */
    private class SendTap(
        private val io: DatagramBatchIo,
        private val sent: ConcurrentLinkedQueue<ByteArray>,
    ) : DatagramBatchIo by io {
        override fun send(batch: SendBatch): SendBatchResult {
            for (n in 0 until batch.pending) {
                val at = batch.offsetOf(n)
                sent += ByteArray(batch.lengthOf(n)) { batch.storage.owner[at + it] }
            }
            return io.send(batch)
        }
    }

    private const val PAYLOAD = 64
    private const val VERSION_END = 5
    private const val RETRY_TAG = 16
}
