package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.deterministic
import com.ditchoom.io.writeFully
import com.ditchoom.quic.IdleTimeout
import com.ditchoom.quic.QuicClientOptions
import com.ditchoom.quic.quiche.ScopedReadResult
import com.ditchoom.quic.quiche.read
import com.ditchoom.quic.read
import com.ditchoom.quic.trust.QuicCertificateCheck
import com.ditchoom.transport.tls.ApplicationProtocol
import kotlinx.coroutines.launch
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.seconds

/**
 * When a core endpoint that probes its datagram size sends its probes, on a real core client and server over a 60 ms
 * round trip on virtual time: none while the connection carries little, the first once it has sent bulk.
 */
class CoreDatagramProbeVirtualTests {
    private val options =
        QuicClientOptions.Default
            .withApplicationProtocols(listOf(ApplicationProtocol("test")))
            .withCertificateCheck(QuicCertificateCheck.Skipped)
            .withIdleTimeout((IdleTimeout.After.of(30.seconds) as IdleTimeout.After.Made.Ok).timeout)
            .sizedBy(DatagramSize.Probed)

    @Test
    fun aRequestAndItsReplyLeaveEveryDatagramOfBothEndsAt1200Bytes() =
        VirtualPair.with(options) { pair ->
            val serverSide = pair.accept()
            val got = IntArray(2)
            launch {
                val stream = serverSide.acceptStream()
                while (got[0] < REQUEST && stream.read(1.hours) { got[0] += it.remaining() } is ScopedReadResult.Data<*>) Unit
                stream.writeFully(bytes(REPLY), 1.hours)
            }
            launch {
                val stream = pair.client.connection.openStream()
                stream.writeFully(bytes(REQUEST), 1.hours)
                while (got[1] < REPLY && stream.read(1.hours) { got[1] += it.remaining() } is ScopedReadResult.Data<*>) Unit
            }
            pair.runUntil { got[1] == REPLY }
            pair.runFor(5.seconds)
            assertEquals(REQUEST, got[0])
            assertEquals(emptyList(), pair.over1200(End.Client), "the client's datagrams over 1200")
            assertEquals(emptyList(), pair.over1200(End.Server), "the server's datagrams over 1200")
        }

    @Test
    fun aBulkUploadProbesOnceItHasSentTwentyProbesWorthAndThenFillsTheConfiguredSize() =
        VirtualPair.with(options) { pair ->
            val serverSide = pair.accept()
            val got = IntArray(1)
            launch {
                val stream = serverSide.acceptStream()
                while (got[0] < BULK && stream.read(1.hours) { got[0] += it.remaining() } is ScopedReadResult.Data<*>) Unit
            }
            launch {
                pair.client.connection
                    .openStream()
                    .writeFully(bytes(BULK), 1.hours)
            }
            pair.runUntil(within = 60.seconds) { got[0] == BULK }
            val sizes = pair.sentBy(End.Client).map { it.bytes.size }
            val first = sizes.indexOfFirst { it > SMALLEST }
            assertTrue(first >= 0, "the client probed")
            assertEquals(CONFIGURED, sizes[first], "the probe is of the configured size")
            val before = sizes.take(first).sum()
            assertTrue(before >= PROBE_AFTER, "the probe left after $before bytes, under $PROBE_AFTER")
            val grown = sizes.drop(first + 1).count { it == CONFIGURED }
            assertTrue(grown >= 50, "$grown datagrams of the configured size followed the probe")
            assertEquals(emptyList(), pair.over1200(End.Server), "the server's datagrams over 1200")
        }

    /**
     * The default options on a link that carries 1350 bytes, so the default 1452 does not fit: both ends sent 1200-byte
     * datagrams until a probe was due, and then only probes were larger than the link: a probe is lost, the datagrams
     * that carry data are not, and the transfer completes and reaches datagrams larger than 1200 that cross.
     */
    @Test
    fun theDefaultSizeNeverSendsDataLargerThanTheLinkCarriesAndTheTransferCompletes() {
        assertEquals(
            CONFIGURED.bytes,
            QuicClientOptions.Default.withApplicationProtocols(listOf(ApplicationProtocol("test"))).maxUdpPayloadSize,
        )
        VirtualPair.with(options) { pair ->
            pair.carries = NARROW_LINK
            val serverSide = pair.accept()
            val got = IntArray(2)
            launch {
                val stream = serverSide.acceptStream()
                while (got[0] < NARROW_BULK && stream.read(1.hours) { got[0] += it.remaining() } is ScopedReadResult.Data<*>) Unit
                stream.writeFully(bytes(NARROW_BULK), 1.hours)
            }
            launch {
                val stream = pair.client.connection.openStream()
                stream.writeFully(bytes(NARROW_BULK), 1.hours)
                while (got[1] < NARROW_BULK && stream.read(1.hours) { got[1] += it.remaining() } is ScopedReadResult.Data<*>) Unit
            }
            pair.runUntil(within = 600.seconds) { got[1] == NARROW_BULK }
            assertEquals(NARROW_BULK, got[0], "the server received the upload")
            for (end in End.entries) {
                val sizes = pair.sentBy(end).map { it.bytes.size }
                val tooBig = sizes.filter { it > NARROW_LINK }
                val first = sizes.indexOfFirst { it > SMALLEST }
                assertTrue(first >= 0, "$end probed")
                assertTrue(sizes.take(first).sum() >= PROBE_AFTER_NARROW, "$end probed after ${sizes.take(first).sum()} bytes")
                // A probe repeats three times a size; data never does, so it cannot be what crosses a link too narrow for it.
                assertTrue(
                    tooBig
                        .groupingBy { it }
                        .eachCount()
                        .values
                        .all { it <= PROBES_A_SIZE },
                    "$end: datagrams over the link $tooBig",
                )
                val carried = sizes.filter { it in (SMALLEST + 1)..NARROW_LINK }
                assertTrue(
                    carried.size >= 50,
                    "$end sent ${carried.size} datagrams above 1200 that the link carries; sizes ${sizes.groupingBy {
                        it
                    }.eachCount().filterKeys { it > SMALLEST }}",
                )
            }
        }
    }

    private fun VirtualPair.over1200(end: End): List<Int> = sentBy(end).map { it.bytes.size }.filter { it > SMALLEST }

    private fun bytes(size: Int) =
        BufferFactory.deterministic().allocate(size.bytes).apply {
            repeat(size) { writeByte(it.toByte()) }
            resetForRead()
        }

    private companion object {
        const val SMALLEST = 1200
        const val CONFIGURED = 1452

        /** What a link carries that the default size cannot: the 1350 an older default advertised. */
        const val NARROW_LINK = 1350
        const val PROBE_AFTER = 20 * CONFIGURED
        const val PROBE_AFTER_NARROW = 20 * 1200
        const val PROBES_A_SIZE = 3
        const val REQUEST = 300
        const val REPLY = 1000
        const val BULK = 512 * 1024
        const val NARROW_BULK = 4 * 1024 * 1024
    }
}
