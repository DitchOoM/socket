package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.bytes
import com.ditchoom.quic.IdleTimeout
import com.ditchoom.quic.PeerVerification
import com.ditchoom.quic.QuicOptions
import com.ditchoom.quic.quiche.ScopedReadResult
import com.ditchoom.quic.quiche.read
import com.ditchoom.quic.read
import com.ditchoom.transport.ApplicationProtocol
import com.ditchoom.transport.writeFully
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
        QuicOptions(
            applicationProtocols = listOf(ApplicationProtocol("test")),
            peerVerification = PeerVerification.Skipped,
            idleTimeout = IdleTimeout.After(30.seconds),
        ).sizedBy(DatagramSize.Probed)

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

    private fun VirtualPair.over1200(end: End): List<Int> = sentBy(end).map { it.bytes.size }.filter { it > SMALLEST }

    private fun bytes(size: Int) =
        BufferFactory.Default.allocate(size.bytes).apply {
            repeat(size) { writeByte(it.toByte()) }
            resetForRead()
        }

    private companion object {
        const val SMALLEST = 1200
        const val CONFIGURED = 1350
        const val PROBE_AFTER = 20 * CONFIGURED
        const val REQUEST = 300
        const val REPLY = 1000
        const val BULK = 512 * 1024
    }
}
