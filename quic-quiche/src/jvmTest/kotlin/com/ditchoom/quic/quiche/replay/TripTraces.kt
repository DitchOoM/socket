package com.ditchoom.quic.quiche.replay

import com.ditchoom.buffer.ByteCount
import com.ditchoom.buffer.bytes
import com.ditchoom.quic.LinkClass
import com.ditchoom.quic.quiche.PairOpening
import com.ditchoom.quic.quiche.PairSession
import com.ditchoom.quic.quiche.core.conn.HandshakeBound
import com.ditchoom.quic.quiche.core.conn.HandshakeRule
import com.ditchoom.quic.quiche.core.edge.DatagramSize
import com.ditchoom.quic.quiche.core.observe.DriverCall
import com.ditchoom.trace.TraceEvent
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.util.zip.GZIPInputStream
import kotlin.time.Duration.Companion.seconds

/**
 * One end's trace of one connection: gzip parts `<name>-<five digits>.gz` (or `.kept.gz`) in order, or one plain `<name>.trace`. A
 * recorder that was stopped leaves a part with no gzip end that may stop inside a line: the whole lines before it count.
 */
internal class TripTrace(
    val name: String,
    private val parts: List<File>,
) {
    val bytes: Long get() = parts.sumOf { it.length() }

    fun events(): List<TraceEvent> = lines(Int.MAX_VALUE).map(TraceEvent::parse)

    /** The first datagrams of the file, which name its connection: a client's begin with one it sent, a server's with one it received. */
    val opening: List<TraceEvent> by lazy {
        lines(HEAD).map(TraceEvent::parse).filter { it is TraceEvent.DgramIn || it is TraceEvent.DgramOut }
    }

    private fun lines(limit: Int): List<String> {
        val lines = ArrayList<String>()
        for (part in parts) {
            val text = textOf(part, limit)
            lines += text.substring(0, text.lastIndexOf('\n') + 1).lines().filter { it.isNotEmpty() }
            if (limit != Int.MAX_VALUE) break
        }
        return lines
    }

    private fun textOf(
        part: File,
        limit: Int,
    ): String {
        val bytes = ByteArrayOutputStream()
        val chunk = ByteArray(1 shl 16)
        try {
            (if (part.name.endsWith(".gz")) GZIPInputStream(part.inputStream()) else part.inputStream()).use { from ->
                while (bytes.size() < limit) {
                    val n = from.read(chunk)
                    if (n < 0) break
                    bytes.write(chunk, 0, n)
                }
            }
        } catch (_: IOException) {
        }
        return bytes.toString(Charsets.UTF_8)
    }

    private companion object {
        const val HEAD = 1 shl 18
    }
}

/** Both ends' traces of one connection. */
internal class TripPair(
    val client: TripTrace,
    val server: TripTrace,
)

/** The connections of a folder: the [pairs] that can be played, and how many ends stand alone. */
internal class TripTraces(
    val pairs: List<TripPair>,
    val clientsAlone: Int,
    val serversAlone: Int,
    val noOpening: Int,
) {
    companion object {
        private val PART = Regex("(trace-.+)-(\\d{5})(?:\\.kept)?\\.gz")

        /**
         * Every connection of [folder], at any depth. A folder may hold several copies of one trace, taken while it grew: the longest is
         * read. Two traces are one connection when the server's first datagram is among the client's first.
         */
        fun of(folder: File): TripTraces {
            val files = folder.walkTopDown().filter { it.isFile }.toList()
            val parted =
                files
                    .mapNotNull { file ->
                        PART.matchEntire(file.name)?.let { Triple(File(file.parentFile, it.groupValues[1]), it.groupValues[2], file) }
                    }.groupBy({ it.first }, { it.second to it.third })
                    .map { (name, parts) -> TripTrace(name.name, parts.sortedBy { it.first }.map { it.second }) }
            val plain = files.filter { it.name.endsWith(".trace") }.map { TripTrace(it.name.removeSuffix(".trace"), listOf(it)) }
            val clients = HashMap<String, TripTrace>()
            val servers = HashMap<String, TripTrace>()
            var none = 0
            for (trace in parted + plain) {
                when (val first = trace.opening.firstOrNull()) {
                    is TraceEvent.DgramOut -> clients.keepLonger(first.payloadHex, trace)
                    is TraceEvent.DgramIn -> servers.keepLonger(first.payloadHex, trace)
                    else -> none++
                }
            }
            val pairs =
                clients.values.mapNotNull { client ->
                    client.opening
                        .filterIsInstance<TraceEvent.DgramOut>()
                        .take(FIRST_FLIGHTS)
                        .firstNotNullOfOrNull { servers[it.payloadHex] }
                        ?.let { TripPair(client, it) }
                }
            return TripTraces(pairs.sortedBy { it.client.name }, clients.size - pairs.size, servers.size - pairs.size, none)
        }

        private fun HashMap<String, TripTrace>.keepLonger(
            connection: String,
            trace: TripTrace,
        ) {
            if (trace.bytes > (get(connection)?.bytes ?: -1)) put(connection, trace)
        }

        private const val FIRST_FLIGHTS = 12
    }
}

/**
 * What the ends of the trip's connections were configured with, which a trace does not say. A trace whose name holds `h3` is of an HTTP/3
 * client; the others are of the trip's echo protocol.
 */
internal object TripOptions {
    private val phone = HandshakeRule.adaptive(80_000_000, 25_000_000, HandshakeBound.UntilClosed, LinkClass.Unknown).pto
    private val server =
        HandshakeRule.adaptive(HandshakeRule.RFC9002_PRIOR_NANOS, 25_000_000, HandshakeBound.UntilClosed, LinkClass.Unknown).pto

    /** The client's options and the server's. */
    fun ends(
        http3: Boolean,
        largest: ByteCount,
    ): Pair<TransportSetup, TransportSetup> {
        val transport =
            TransportSetup(
                largest = largest,
                idleTimeout = 30.seconds,
                datagramSize = DatagramSize.Probed,
                activeMigration = ActiveMigration.Allowed,
            )
        return transport.copy(maxStreamsBidi = 0, maxStreamsUni = if (http3) 100 else 0) to
            transport.copy(maxStreamsBidi = 16, maxStreamsUni = 8)
    }

    fun convert(
        name: String,
        client: List<TraceEvent>,
        server: List<TraceEvent>,
        unsaid: PairSession,
    ): RecordingToRun.Converted {
        val http3 = "h3" in name
        val largest = (client + server).filterIsInstance<TraceEvent.DgramOut>().maxOfOrNull { it.payloadHex.length / 2 } ?: 0
        // The library's own size is 1452; anything above it was found on a loopback interface, whatever the size the ends began with.
        val (clientEnd, serverEnd) = ends(http3, (if (largest in 1201..1452) 1452 else 1200).bytes)
        val converted =
            RecordingToRun.convert(
                name,
                if (http3) "h3" else "walk/1",
                client,
                server,
                clientEnd,
                serverEnd,
                opening = PairOpening(phone, this.server, unsaid, "127.0.0.1"),
            )
        // Where a file does not say which numbers were skipped, none is: a drawn skip is an input the recording never had.
        val saysSkips = listOf(client, server).all { editionOf(it) >= SKIPS_SAID }
        return if (converted is RecordingToRun.Converted.Run && !saysSkips) {
            RecordingToRun.Converted.Run(converted.run.skipping(emptySet(), emptySet()))
        } else {
            converted
        }
    }

    fun editionOf(end: List<TraceEvent>): Long =
        end.filterIsInstance<TraceEvent.DriverCall>().firstOrNull { it.call == DriverCall.Edition.name }?.a ?: 0

    /** The first edition whose recordings say which packet numbers were skipped. */
    const val SKIPS_SAID = 2L
}
