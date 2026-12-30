package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.pool.BufferPool
import com.ditchoom.io.writeFully
import com.ditchoom.quic.IdleTimeout
import com.ditchoom.quic.QuicClientOptions
import com.ditchoom.quic.quiche.ScopedReadResult
import com.ditchoom.quic.quiche.read
import com.ditchoom.quic.read
import com.ditchoom.quic.trust.QuicCertificateCheck
import com.ditchoom.quic.tuning.CongestionControl
import com.ditchoom.transport.tls.ApplicationProtocol
import kotlinx.coroutines.launch
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * A core client and server whose interfaces carry a 9000-byte MTU, over a 60 ms round trip on virtual time: on a link
 * that carries it, one probe finds the whole ceiling; on a link that carries 1500, the lost ceiling probes cost no
 * congestion-window cut and no data, and the datagrams settle at what the link carries.
 */
class CoreJumboProbeVirtualTests {
    private val options =
        QuicClientOptions.Default
            .withApplicationProtocols(listOf(ApplicationProtocol("test")))
            .withCertificateCheck(QuicCertificateCheck.Skipped)
            .withIdleTimeout((IdleTimeout.After.of(30.seconds) as IdleTimeout.After.Made.Ok).timeout)
            .sizedBy(DatagramSize.Probed)

    @Test
    fun aJumboLinkIsFoundByOneProbeAndCarriesJumboDatagramsARoundTripLater() =
        VirtualPair.with(options, ceiling = JUMBO) { pair ->
            val read = upload(pair)
            assertEquals(BULK, read.bytes, "the server read the upload")
            assertEquals(read.expected, read.sum, "the bytes the server read")
            val sent = pair.sentBy(End.Client)
            val probe = sent.indexOfFirst { it.bytes.size > CONFIGURED }
            assertTrue(probe >= 0, "the client probed")
            assertEquals(CEILING, sent[probe].bytes.size, "the first probe asks for the whole ceiling")
            val next = sent.drop(probe + 1).first { it.bytes.size == CEILING }
            val after = (next.at - sent[probe].at).nanoseconds()
            assertTrue(after <= ROUND_TRIP + 5.milliseconds, "the next ceiling-sized datagram left $after after the probe")
            assertTrue(sent.count { it.bytes.size == CEILING } >= 100, "the upload filled the ceiling")
            assertEquals(CEILING.toLong(), pair.clientFirstPath().pmtu, "the client's PMTU")
            assertEquals(0L, pair.clientFirstPath().lost, "packets counted lost")
        }

    /** Under CUBIC, whose window falls only on a congestion event: a cut would be a lost probe counted as congestion. */
    @Test
    fun aLinkSmallerThanTheCeilingFallsBackWithNoCongestionCutAndNoLostData() =
        VirtualPair.with(options.withCongestionControl(CongestionControl.Cubic()), ceiling = JUMBO) { pair ->
            pair.carries = ETHERNET
            val windows = ArrayList<Long>()
            val read = upload(pair) { windows.add(pair.clientFirstPath().cwnd) }
            assertEquals(BULK, read.bytes, "the server read the upload")
            assertEquals(read.expected, read.sum, "the bytes the server read")
            pair.runFor(5.seconds)
            val sent = pair.sentBy(End.Client).map { it.bytes.size }
            assertEquals(CEILING, sent.first { it > CONFIGURED }, "the first probe asked for the ceiling")
            val pmtu = pair.clientFirstPath().pmtu
            assertTrue(pmtu in (CONFIGURED + 1)..ETHERNET.toLong(), "the search settled at $pmtu")
            assertEquals(0L, pair.clientFirstPath().lost, "packets counted lost: a lost probe is not one")
            val cuts = windows.zipWithNext().filter { (before, after) -> after < before }
            assertEquals(emptyList(), cuts, "the congestion window was cut")
        }

    /** What the server read of an upload of [BULK] bytes, and a sum of the bytes to compare with what was sent. */
    private class Read(
        val bytes: Int,
        val sum: Long,
        val expected: Long,
    )

    private suspend fun kotlinx.coroutines.CoroutineScope.upload(
        pair: VirtualPair,
        each: () -> Unit = {},
    ): Read {
        val serverSide = pair.accept()
        var got = 0
        var sum = 0L
        launch {
            val stream = serverSide.acceptStream()
            while (got < BULK &&
                stream.read(1.hours) {
                    while (it.remaining() > 0) {
                        sum += (it.readByte().toLong() and 0xFF) * (got % PRIME + 1)
                        got++
                    }
                } is ScopedReadResult.Data<*>
            ) {
                Unit
            }
        }
        launch {
            pair.client.connection
                .openStream()
                .writeFully(bytes(BULK), 1.hours)
        }
        pair.runUntil(within = 120.seconds) {
            each()
            got == BULK
        }
        var expected = 0L
        for (i in 0 until BULK) expected += (byteAt(i).toLong() and 0xFF) * (i % PRIME + 1)
        return Read(got, sum, expected)
    }

    private fun byteAt(i: Int): Byte = (i * 31 + (i ushr 8)).toByte()

    private fun bytes(size: Int) =
        BufferPool.io.allocate(size.bytes).apply {
            repeat(size) { writeByte(byteAt(it)) }
            resetForRead()
        }

    private fun Long.nanoseconds() = kotlin.time.Duration.parse("${this}ns")

    private companion object {
        const val CONFIGURED = 1452

        /** A 9000-byte MTU less IPv4 and UDP headers. */
        const val CEILING = 8972
        val JUMBO = PathCeiling.Known(CEILING)

        /** A 1500-byte MTU's IPv4 payload. */
        const val ETHERNET = 1472
        const val BULK = 2 * 1024 * 1024
        const val PRIME = 251
        val ROUND_TRIP = 60.milliseconds
    }
}
