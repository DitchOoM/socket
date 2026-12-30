@file:OptIn(ExperimentalIoApi::class, InternalIoApi::class)

package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.freeIfNeeded
import com.ditchoom.buffer.pool.BufferPool
import com.ditchoom.io.ExperimentalIoApi
import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.datagram.DatagramHandler
import com.ditchoom.io.datagram.DatagramReceipt
import com.ditchoom.io.datagram.DatagramSend
import com.ditchoom.io.datagram.ReceiveStep
import com.ditchoom.quic.DatagramOptions
import com.ditchoom.quic.DatagramQueueLength
import com.ditchoom.quic.DatagramSupport
import com.ditchoom.quic.IdleTimeout
import com.ditchoom.quic.PmtuDiscovery
import com.ditchoom.quic.QuicClientOptions
import com.ditchoom.quic.QuicError
import com.ditchoom.quic.asEnd
import com.ditchoom.quic.trust.QuicCertificateCheck
import com.ditchoom.transport.tls.ApplicationProtocol
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertSame
import kotlin.time.Duration.Companion.seconds

/**
 * The datagrams a connection lent to a receiver as one batch and the receiver had not taken yet when the connection
 * ended between two of its steps are not lost: the receives after the end take them, oldest first, ahead of what quiche
 * still held, and then answer with the end.
 */
class CoreDatagramStepsAtEndVirtualTests {
    private val options =
        QuicClientOptions.Default
            .withApplicationProtocols(listOf(ApplicationProtocol("test")))
            .withCertificateCheck(QuicCertificateCheck.Skipped)
            .withIdleTimeout((IdleTimeout.After.of(30.seconds) as IdleTimeout.After.Made.Ok).timeout)
            .withPmtuDiscovery(PmtuDiscovery.Off)
            .withDatagrams(
                DatagramSupport.Enabled(
                    DatagramOptions.Default
                        .withRecvQueueLen(
                            (DatagramQueueLength.of(QUEUE) as DatagramQueueLength.Made.Ok).length,
                        ).withSendQueueLen((DatagramQueueLength.of(QUEUE) as DatagramQueueLength.Made.Ok).length),
                ),
            )

    @Test
    fun datagramsLentAndUnreadWhenThePeerClosesBetweenTwoStepsAreReadAfterTheEndThenTheEnd() =
        VirtualPair.with(options) { pair ->
            val serverSide = pair.accept()
            val receiver = serverSide.coreDatagrams
            send(pair, 1..COUNT)
            val read = ArrayList<Int>()
            val handler = DatagramHandler { read += it.payload.readShort().toInt() }
            assertSame(ReceiveStep.Delivered, receiver.receiveStep(handler), "the first step is lent all $COUNT, reads one")
            assertEquals(listOf(1), read)
            pair.client.connection.closeNow(QuicError.NoError)
            pair.runUntil { serverSide.end() is EdgeEnd.Ended }
            repeat(COUNT - 1) { assertSame(ReceiveStep.Delivered, receiver.receiveStep(handler), "step ${it + 2} after the end") }
            assertEquals((1..COUNT).toList(), read, "every datagram the connection held, in order, none lost at the end")
            val end = assertIs<DatagramReceipt.Closed>(receiver.receiveStep(handler))
            assertEquals(0L, serverSide.counts.datagramsUnheldAtEnd, "nothing was left unread")
            assertEquals("${publicEndOf(assertIs<EdgeEnd.Ended>(serverSide.end()).end).asEnd()}", "${end.end}")
        }

    @Test
    fun theUnreadOfTheLentBatchComesBeforeWhatQuicheStillHeldAtTheEnd() =
        VirtualPair.with(options) { pair ->
            val serverSide = pair.accept()
            val receiver = serverSide.coreDatagrams
            send(pair, 1..3)
            val read = ArrayList<Int>()
            val handler = DatagramHandler { read += it.payload.readShort().toInt() }
            assertSame(ReceiveStep.Delivered, receiver.receiveStep(handler), "lent 1..3, reads 1")
            send(pair, 4..COUNT)
            pair.client.connection.closeNow(QuicError.NoError)
            pair.runUntil { serverSide.end() is EdgeEnd.Ended }
            repeat(COUNT - 1) { assertSame(ReceiveStep.Delivered, receiver.receiveStep(handler)) }
            assertEquals((1..COUNT).toList(), read, "the lent 2 and 3, then quiche's 4..$COUNT: oldest first")
            assertIs<DatagramReceipt.Closed>(receiver.receiveStep(handler))
            assertEquals(0L, serverSide.counts.datagramsUnheldAtEnd)
        }

    private suspend fun send(
        pair: VirtualPair,
        numbers: IntRange,
    ) {
        val channel = pair.client.connection.coreDatagrams
        for (n in numbers) {
            val payload = payloadOf(n)
            assertSame(DatagramSend.Sent, channel.send(payload), "send $n")
            payload.freeIfNeeded()
        }
        pair.runFor(pair.oneWay * 3)
    }

    private fun payloadOf(n: Int): PlatformBuffer =
        BufferPool.io.allocate(PAYLOAD.bytes).apply {
            writeShort(n.toShort())
            repeat(PAYLOAD - 2) { writeByte(0) }
            resetForRead()
        }

    private companion object {
        const val QUEUE = 16
        const val COUNT = 6
        const val PAYLOAD = 32
    }
}
