package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.buffer.ByteCount
import com.ditchoom.buffer.codec.WireSize
import com.ditchoom.quic.DatagramOptions
import com.ditchoom.quic.DatagramQueueLength
import com.ditchoom.quic.DatagramSupport
import com.ditchoom.quic.IdleTimeout
import com.ditchoom.quic.PmtuDiscovery
import com.ditchoom.quic.QuicClientOptions
import com.ditchoom.quic.quiche.core.observe.OpKind
import com.ditchoom.quic.quiche.core.observe.OpOutcome
import com.ditchoom.quic.quiche.core.observe.OpStage
import com.ditchoom.quic.quiche.core.observe.records
import com.ditchoom.quic.trust.QuicCertificateCheck
import com.ditchoom.transport.tls.ApplicationProtocol
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.time.Duration.Companion.seconds

/** A datagram send's completion in the operation trail counts the bytes queued, whether the encoder stated them or not. */
class DatagramOpTrailTests {
    @Test
    fun aValueWhoseSizeIsKnownOnlyOnceEncodedCountsItsEncodedBytes() = sentCounts(Filler(SIZE, WireSize.atLeast(ByteCount.ZERO)))

    @Test
    fun aValueWithAStatedSizeCountsItsBytes() = sentCounts(Filler(SIZE))

    private fun sentCounts(encoder: Filler) =
        VirtualPair.with(options) { pair ->
            pair.accept()
            assertIs<DatagramAnswer.Queued>(
                pair.client.connection.coreDatagrams
                    .offer(Unit, encoder),
            )
            val completed =
                pair.client.parts.conn.ops.trail
                    .records()
                    .filter { it.mark.kind == OpKind.DatagramSend }
                    .map { it.stage }
                    .filterIsInstance<OpStage.Completed>()
                    .single()
            assertEquals(OpOutcome.Sent, completed.outcome)
            assertEquals(SIZE.toLong(), completed.value, "the bytes the datagram send recorded")
        }

    private companion object {
        const val SIZE = 40
        val options =
            QuicClientOptions.Default
                .withApplicationProtocols(listOf(ApplicationProtocol("test")))
                .withCertificateCheck(QuicCertificateCheck.Skipped)
                .withIdleTimeout((IdleTimeout.After.of(30.seconds) as IdleTimeout.After.Made.Ok).timeout)
                .withPmtuDiscovery(PmtuDiscovery.Off)
                .withDatagrams(
                    DatagramSupport.Enabled(
                        DatagramOptions.Default.withSendQueueLen((DatagramQueueLength.of(8) as DatagramQueueLength.Made.Ok).length),
                    ),
                )
    }
}
