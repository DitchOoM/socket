@file:OptIn(InternalQuicApi::class, ExperimentalSansIoApi::class)

package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.pool.BufferPool
import com.ditchoom.quic.AckInClose
import com.ditchoom.quic.CloseAckState
import com.ditchoom.quic.IdleTimeout
import com.ditchoom.quic.IncomingStreams
import com.ditchoom.quic.InternalQuicApi
import com.ditchoom.quic.OwedMoment
import com.ditchoom.quic.PacketCounts
import com.ditchoom.quic.PacketNumbers
import com.ditchoom.quic.PmtuDiscovery
import com.ditchoom.quic.QuicAppErrorCode
import com.ditchoom.quic.QuicClientOptions
import com.ditchoom.quic.QuicConnectionEnd
import com.ditchoom.quic.QuicError
import com.ditchoom.quic.QuicReceiveStream
import com.ditchoom.quic.QuicStream
import com.ditchoom.quic.QuicStreamId
import com.ditchoom.quic.QuicStreamUnfinished
import com.ditchoom.quic.QuicUnfinished
import com.ditchoom.quic.QuicUnfinishedTold
import com.ditchoom.quic.StreamWrite
import com.ditchoom.quic.acceptEachStream
import com.ditchoom.quic.getOrElse
import com.ditchoom.quic.readEach
import com.ditchoom.quic.trust.QuicCertificateCheck
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.UnfinishedWhy
import com.ditchoom.sansio.Where
import com.ditchoom.testkit.flight.EvidenceWritten
import com.ditchoom.testkit.flight.RecordedFailure
import com.ditchoom.trace.TraceEvent
import com.ditchoom.transport.ShutdownReport
import com.ditchoom.transport.tls.ApplicationProtocol
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import java.io.File
import java.nio.file.Files
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * A close report that is not what a test expected explains itself from the one run that failed: the flight bundle of the
 * failed test holds, per stream, what the peer had not acknowledged as the close was issued and as the connection ended, and
 * whether the close's packet carried an ACK. The scenario is the one that took 300 looped runs to understand: the server
 * reads the client's whole write, its ACKs are lost, and its abort's CONNECTION_CLOSE (which carries none) is the last thing the
 * client hears.
 */
class CloseFactsVirtualTests {
    private val directory: File = Files.createTempDirectory("close-facts").toFile()
    private val settings = listOf("core.flight.dir", "core.flight.root", "core.flight.lane")
    private val before = settings.associateWith { System.getProperty(it) }

    @BeforeTest
    fun into() {
        System.setProperty("core.flight.dir", directory.path)
        System.setProperty("core.flight.root", directory.path)
        System.setProperty("core.flight.lane", "close-facts:quic-quiche:jvmTest")
    }

    @AfterTest
    fun back() {
        for ((key, value) in before) if (value == null) System.clearProperty(key) else System.setProperty(key, value)
        directory.deleteRecursively()
    }

    private val options =
        QuicClientOptions.Default
            .withApplicationProtocols(listOf(ApplicationProtocol("test")))
            .withCertificateCheck(QuicCertificateCheck.Skipped)
            .withIdleTimeout((IdleTimeout.After.of(30.seconds) as IdleTimeout.After.Made.Ok).timeout)
            .withPmtuDiscovery(PmtuDiscovery.Off)
            .withIncomingStreams(IncomingStreams.Accept())

    /** The test below expects [ShutdownReport.Clean] where the server's ACKs were lost: its bundle says why it is not. */
    @Test
    fun aReportMismatchBundleCarriesEachStreamsSplitAndTheAckAtClose() {
        val failure =
            assertFailsWith<RecordedFailure> {
                VirtualPair.with(options) { pair ->
                    assertEquals(ShutdownReport.Clean, serverAbortsAfterTheWholePayload(pair))
                }
            }
        val files = assertIs<EvidenceWritten.Files>(failure.evidence)
        val bundle =
            files.paths
                .map { it.text }
                .filter { it.endsWith(".trace") }
                .joinToString("\n") { File(it).readText() }
        val events = bundle.lines().filter { it.isNotBlank() && it.startsWith("v1 ") }.map { TraceEvent.parse(it) }

        // The client's account as its end read it: the tail went out and no ACK covers it.
        val ended = events.filterIsInstance<TraceEvent.StreamOwed>().filter { it.moment == OwedMoment.Ended.name }
        val stream = ended.single { it.written == PAYLOAD.toLong() }
        assertTrue(stream.sent > stream.acked, "the tail went out and no ACK covers it: $stream")

        // The server's abort: its close packet holds no ACK, whatever it had read.
        val acks = events.filterIsInstance<TraceEvent.AcksAtClose>().single()
        assertEquals(AckInClose.NoneInClosePacket.name, acks.ackInClose)
        assertEquals(PacketNumbers.NotVisible.toString(), acks.packetNumbers)
        assertTrue(acks.packetsSent > 0L && acks.packetsReceived > 0L, "quiche's packet counts at the close: $acks")
        assertTrue("STREAM_OWED Ended" in bundle && "ACKS_AT_CLOSE NoneInClosePacket NotVisible" in bundle, bundle)
    }

    /** A close issued while the peer has acknowledged none of a stream's bytes records that stream as the close left it. */
    @Test
    fun aCloseIssuedWithUnacknowledgedBytesRecordsEachStreamAtThatMoment() {
        val failure =
            assertFailsWith<RecordedFailure> {
                VirtualPair.with(options) { pair ->
                    val server = pair.accept().public()
                    val client = pair.client.connection.public()
                    launch { server.acceptEachStream { } }
                    pair.hold(End.Server)
                    var written = false
                    launch {
                        val stream = client.open().getOrElse { throw AssertionError("no stream: $it") }
                        assertIs<StreamWrite.Written>(stream.send.seam.writeAndFree(payload()))
                        written = true
                    }
                    pair.runUntil { written }
                    var closed = false
                    launch {
                        client.abort(QuicError.ApplicationError(CLOSE_CODE))
                        closed = true
                    }
                    pair.runUntil { closed }
                    throw AssertionError("planted")
                }
            }
        val files = assertIs<EvidenceWritten.Files>(failure.evidence)
        val events =
            files.paths
                .map { it.text }
                .filter { it.endsWith(".trace") }
                .flatMap { File(it).readLines() }
                .filter { it.startsWith("v1 ") }
                .map { TraceEvent.parse(it) }
        val issued = events.filterIsInstance<TraceEvent.StreamOwed>().single { it.moment == OwedMoment.CloseIssued.name }
        assertEquals(PAYLOAD.toLong(), issued.written)
        assertEquals(0L, issued.acked, "the server's ACKs are held: nothing of the write is acknowledged")
        assertEquals(PAYLOAD.toLong(), issued.sent, "every byte left in a packet before the close")
    }

    @Test
    fun theCloseFactWritesTheAckStateAndEachStreamsSplit() {
        val owed = QuicStreamUnfinished(QuicStreamId(4L), 0.bytes, 3_000.bytes, 2_000.bytes)
        val fact =
            CloseAckState(
                Where.Link("quic#t"),
                AckInClose.NoneInClosePacket,
                PacketNumbers.NotVisible,
                PacketCounts(12L, 9L, 1L, 2_000.bytes),
                listOf(owed),
            )
        val line = fact.toString()
        assertTrue("ackInClose=NoneInClosePacket" in line, line)
        assertTrue("packetNumbers=NotVisible" in line, line)
        assertTrue("stream4=QuicStream(notSent=0 B, sentNoAck=3000 B, acked=2000 B)" in line, line)
    }

    @Test
    fun anUnfinishedConnectionIsToldWithItsStreamsAndItsOwnDatagrams() {
        val unfinished =
            QuicUnfinished(
                Where.Link("quic#t"),
                UnfinishedWhy.Immediate,
                listOf(QuicStreamUnfinished(QuicStreamId(0L), 0.bytes, 3_000.bytes, 2_000.bytes)),
                2,
            )
        val line = QuicUnfinishedTold(Where.Link("quic#t"), unfinished).toString()
        assertTrue("item=quic#t, why=Immediate" in line, line)
        assertTrue("stream0=QuicStream(notSent=0 B, sentNoAck=3000 B, acked=2000 B), datagramsNotSent=2" in line, line)
    }

    /**
     * The client writes [PAYLOAD] bytes with the server's datagrams held; the server's handler reads them all; the server's ACKs
     * are lost, and only then the server aborts and its CONNECTION_CLOSE is let out. Returns the client's close report.
     */
    private suspend fun CoroutineScope.serverAbortsAfterTheWholePayload(pair: VirtualPair): ShutdownReport {
        val server = pair.accept().public()
        val client = pair.client.connection.public()
        var seen = 0
        launch {
            server.acceptEachStream {
                val receive = if (this is QuicStream) this.receive else this as QuicReceiveStream
                receive.seam.readEach { seen += it.remaining() }
            }
        }
        pair.hold(End.Server)
        var written = false
        launch {
            val stream = client.open().getOrElse { throw AssertionError("no stream: $it") }
            assertIs<StreamWrite.Written>(stream.send.seam.writeAndFree(payload()))
            written = true
        }
        pair.runUntil { written && seen == PAYLOAD }
        pair.runFor(50.milliseconds)
        assertTrue(pair.heldFrom(End.Server) > 0, "the server acknowledged what it read")
        pair.link.takeHeld(End.Server)
        pair.hold(End.Server)
        launch { server.abort(QuicError.ApplicationError(CLOSE_CODE)) }
        pair.runUntil { pair.heldFrom(End.Server) > 0 }
        pair.release(End.Server)
        var report: ShutdownReport? = null
        launch {
            assertEquals(
                QuicAppErrorCode(CLOSE_CODE),
                assertIs<QuicConnectionEnd.Closed.ByPeer.App>(client.awaitQuicEnd()).code,
            )
            report = client.close()
        }
        pair.runUntil { report != null }
        return report!!
    }

    private fun payload() =
        BufferPool.io.allocate(PAYLOAD.bytes).apply {
            repeat(PAYLOAD) { writeByte(it.toByte()) }
            resetForRead()
        }

    private companion object {
        const val PAYLOAD = 5_000
        const val CLOSE_CODE = 0x77L
    }
}
