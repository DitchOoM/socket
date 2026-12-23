@file:OptIn(com.ditchoom.sansio.ExperimentalSansIoApi::class)

package com.ditchoom.tcp

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.managed
import com.ditchoom.buffer.readText
import com.ditchoom.io.Clocks
import com.ditchoom.sansio.testkit.conformance.Case
import com.ditchoom.sansio.testkit.conformance.CaseId
import com.ditchoom.sansio.testkit.conformance.ConformanceTable
import com.ditchoom.sansio.testkit.conformance.Script
import com.ditchoom.sansio.testkit.conformance.Step
import com.ditchoom.sansio.testkit.conformance.WorkBudget
import com.ditchoom.sansio.testkit.conformance.script
import com.ditchoom.transport.TransportException
import com.ditchoom.transport.TransportFailure
import kotlinx.coroutines.runBlocking
import java.nio.ByteBuffer
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLEngine
import kotlin.time.Duration

/** What reading a TLS stream gave, in order: the text of every record that came whole, then how each read after it ended. */
internal data class StreamReads(
    val text: String,
    val ends: List<String>,
)

/**
 * [TlsRecords], the record layer under every JVM TLS socket, reading a TLS stream the peer's bytes build, cut at every byte
 * boundary ([Script.splits]: whole, one byte at a time, and a cut at every offset of each record): the answer must not
 * depend on where the network cut the stream. Through JSSE and Conscrypt (Android's engine), TLS 1.2 and 1.3.
 *
 * The stream is two records and a close_notify, or less of them: a clean end only after close_notify
 * (RFC 8446 section 6.1: truncation is no clean end), a FIN or an RST before it is [SocketClosedException.EndUnconfirmed]
 * or a reset, each read after the first failure fails the same way, and a record that fails its check is a typed
 * [SSLSocketException] and nothing after it is read.
 *
 * A row's bytes are the engines' own, sealed under keys each run's handshake draws, so a case holds the lengths of the pieces
 * the peer sends (the same on every run: no padding, a record's size is its text's plus the AEAD's) and the run puts that
 * run's bytes in their place.
 */
internal class TlsRecordsTable : ConformanceTable<StreamReads>("tls-records") {
    // A run is a handshake, a few records and about one read a piece: the units are the steps and bytes it plays.
    override val workBudget get() = WorkBudget(base = 16, perByte = 3)

    private enum class Provider(
        val label: String,
        val context: () -> SSLContext,
    ) {
        UsingJsse("JSSE", { SSLContext.getInstance("TLS") }),
        UsingConscrypt("Conscrypt", { SSLContext.getInstance("TLS", org.conscrypt.Conscrypt.newProvider()) }),
    }

    private enum class Shape(
        val rule: String,
    ) {
        /** Two records, close_notify, FIN. */
        Clean("two records and close_notify, then FIN"),

        /** Two records, FIN. */
        Truncated("two records then FIN, no close_notify"),

        /** Two records, RST. */
        Reset("two records then RST, no close_notify"),

        /** The second record cut short, FIN. */
        CutRecord("the second record cut short, then FIN"),

        /** Three bytes of a record, FIN. */
        CutHeader("a record header cut short, then FIN"),

        /** The second record's last byte changed. */
        Corrupt("the second record fails its check"),
    }

    class Row(
        val id: CaseId.Rfc,
        internal val provider: String,
        val version: String,
        internal val shape: String,
    )

    private class Wire(
        val client: SSLEngine,
        /** The first record, the second, the close_notify. */
        val records: List<ByteArray>,
    )

    private fun wire(
        provider: Provider,
        version: String,
    ): Wire {
        val client = provider.context().apply { init(null, arrayOf(TrustAll), null) }.createSSLEngine("localhost", 443)
        val server = testServerTlsContext().createSSLEngine()
        client.useClientMode = true
        server.useClientMode = false
        client.enabledProtocols = arrayOf(version)
        handshakeEngines(client, server)
        val first = seal(server, FIRST)
        val second = seal(server, SECOND)
        server.closeOutbound()
        return Wire(client, listOf(first, second, seal(server, "")))
    }

    private val cases0: List<Pair<Row, Case<StreamReads>>> =
        buildList {
            for (provider in Provider.entries) {
                for (version in listOf("TLSv1.2", "TLSv1.3")) {
                    val sizes = wire(provider, version).records.map { it.size }
                    val (one, two, close) = sizes
                    for (shape in Shape.entries) {
                        val id = CaseId.Rfc(8446, "6.1", "${provider.label} $version: ${shape.rule}")
                        val peer: List<Int> =
                            when (shape) {
                                Shape.Clean -> listOf(one, two, close)
                                Shape.Truncated, Shape.Reset, Shape.Corrupt -> listOf(one, two)
                                Shape.CutRecord -> listOf(one, two / 2)
                                Shape.CutHeader -> listOf(3)
                            }
                        val reads =
                            when (shape) {
                                Shape.Clean -> StreamReads(FIRST + SECOND, listOf("end", "end"))
                                Shape.Truncated -> StreamReads(FIRST + SECOND, listOf("EndUnconfirmed", "EndUnconfirmed"))
                                Shape.Reset -> StreamReads(FIRST + SECOND, listOf("ConnectionReset", "ConnectionReset"))
                                Shape.CutRecord -> StreamReads(FIRST, listOf("EndUnconfirmed", "EndUnconfirmed"))
                                Shape.CutHeader -> StreamReads("", listOf("EndUnconfirmed", "EndUnconfirmed"))
                                Shape.Corrupt -> StreamReads(FIRST, listOf("Platform", "Platform"))
                            }
                        val steps =
                            script {
                                for (n in peer) peer(placeholder(n))
                                when (shape) {
                                    Shape.Reset -> linkLost()
                                    Shape.Corrupt -> Unit
                                    else -> peerFinishes()
                                }
                            }
                        add(Row(id, provider.label, version, shape.name) to Case(id, steps, reads))
                    }
                }
            }
        }

    val rows: List<Row> = cases0.map { it.first }

    override val cases: List<Case<StreamReads>> = cases0.map { it.second }

    override fun observe(
        case: Case<StreamReads>,
        steps: List<Step>,
    ): StreamReads {
        val row = rows.first { it.id == case.id }
        val provider = Provider.entries.first { it.label == row.provider }
        val w = wire(provider, row.version)
        var wire = w.records.reduce(ByteArray::plus)
        val total = steps.filterIsInstance<Step.Peer>().sumOf { it.bytes.remaining() }
        check(total <= wire.size) { "the run's records are shorter (${wire.size}) than the case's ($total): sizes are not deterministic" }
        if (row.shape == Shape.Corrupt.name) {
            val end = w.records[0].size + w.records[1].size
            wire = wire.copyOf().also { it[end - 1] = (it[end - 1] + 1).toByte() }
        }
        return read(w.client, wire, steps)
    }

    /** The stream [steps] describe, read through [TlsRecords] until two reads in a row ended it. */
    private fun read(
        client: SSLEngine,
        wire: ByteArray,
        steps: List<Step>,
    ): StreamReads =
        runBlocking {
            // What each rawRead delivers, in order: a piece of the wire, then the end the script says.
            val pieces = ArrayDeque<Any>()
            var at = 0
            for (step in steps) {
                when (step) {
                    is Step.Peer -> {
                        val n = step.bytes.remaining()
                        pieces += ByteBuffer.wrap(wire, at, n).slice()
                        at += n
                    }
                    Step.PeerFinishes -> pieces += End.Fin
                    Step.LinkLost -> pieces += End.Rst
                    is Step.Advance -> Unit
                }
            }
            val records =
                TlsRecords(
                    client,
                    rawRead = { room, _ ->
                        // The room is asked for when bytes are given, as the socket does.
                        val into by lazy(LazyThreadSafetyMode.NONE) { room.room() }
                        when (val next = pieces.firstOrNull()) {
                            null, End.Fin -> throw TransportException(TransportFailure.Closed.EndOfStream)
                            End.Rst -> throw TransportException(TransportFailure.Closed.ConnectionReset())
                            is ByteBuffer -> {
                                val n = minOf(next.remaining(), into.byteBuffer.remaining())
                                val limit = next.limit()
                                next.limit(next.position() + n)
                                into.byteBuffer.put(next)
                                next.limit(limit)
                                if (!next.hasRemaining()) pieces.removeFirst()
                                n
                            }
                            else -> error("unknown piece $next")
                        }
                    },
                    rawWrite = { _, _ -> error("nothing is written here") },
                    bufferFactory = BufferFactory.managed(),
                    plaintexts = plaintextsOf(BufferFactory.managed()),
                    ciphertextBytes = RECORD_ROOM,
                    clock = Clocks.System.monotonic,
                    answerWithin = Duration.INFINITE,
                )
            val text = StringBuilder()
            val ends = ArrayList<String>()
            while (ends.size < 2) {
                try {
                    val read = records.unwrap(Duration.INFINITE)
                    if (read.remaining() == 0) {
                        ends += "end"
                    } else {
                        check(ends.isEmpty()) { "data after $ends" }
                        text.append(read.readText(read.remaining()))
                        records.giveBack(read)
                    }
                } catch (thrown: TransportException) {
                    when (thrown.failure) {
                        is TransportFailure.Timeout -> Unit // nothing yet: read on
                        is TransportFailure.Closed, is TransportFailure.Tls -> ends += thrown.failure::class.simpleName.orEmpty()
                        else -> throw thrown
                    }
                }
            }
            StreamReads(text.toString(), ends)
        }

    private enum class End { Fin, Rst }

    private companion object {
        const val FIRST = "first"
        const val SECOND = "the second one"

        /** A peer step of [n] bytes whose content a run replaces. */
        fun placeholder(n: Int): ReadBuffer {
            val buffer = BufferFactory.managed().allocate(n.bytes)
            repeat(n) { buffer.writeByte(0) }
            buffer.resetForRead()
            return buffer
        }
    }
}
