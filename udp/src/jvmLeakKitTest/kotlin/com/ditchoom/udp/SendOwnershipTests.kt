@file:OptIn(ExperimentalDatagramApi::class, ExperimentalIoApi::class)

package com.ditchoom.udp

import com.ditchoom.address.BindTo
import com.ditchoom.address.IpAddress
import com.ditchoom.address.LocalPort
import com.ditchoom.buffer.freeIfNeeded
import com.ditchoom.io.ExperimentalIoApi
import com.ditchoom.io.datagram.DatagramReceipt
import com.ditchoom.io.datagram.DatagramSend
import com.ditchoom.io.datagram.receive
import com.ditchoom.leakkit.CallerPayloads
import com.ditchoom.transport.ExperimentalDatagramApi
import com.ditchoom.transport.datagram.AnyPeerDatagramChannel
import com.ditchoom.transport.datagram.close
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertSame
import kotlin.time.Duration.Companion.seconds

/**
 * The ownership contract of a datagram send ([com.ditchoom.io.datagram.Datagrams.AnyPeer.send]), against a pooled payload the caller took from the I/O pool: the sink
 * borrows it for the call and never frees it, whether the datagram was sent, refused (too large, the channel closed) or the caller was
 * cancelled, so the payload is still the caller's afterwards, intact, out of the pool once, and freed once, by the caller. A send never
 * waits on the peer, so there is no cancelled-mid-send case: a caller already cancelled gets its cancellation and its payload.
 */
class SendOwnershipTests {
    private val payloads = CallerPayloads()

    private suspend fun bind(): AnyPeerDatagramChannel =
        UdpSocket.bind(BindTo.at(IpAddress("127.0.0.1"), LocalPort.Ephemeral), bufferFactory = datagramMemory())

    @Test
    fun aSentDatagramLeavesThePayloadWithTheCaller() =
        runTest {
            val sender = bind()
            val receiver = bind()
            try {
                val payload = payloads.payload(SMALL)
                assertSame(DatagramSend.Sent, sender.send(receiver.localAddress, payload))
                // The datagram comes over a real socket: the wait for it counts real time, not the test's virtual one.
                val receipt = withContext(Dispatchers.Default) { withTimeout(WAIT) { receiver.receive { it.copy() } } }
                val got = assertIs<DatagramReceipt.Received<*>>(receipt).value
                assertIs<com.ditchoom.buffer.PlatformBuffer>(got)
                assertEquals(SMALL, got.remaining(), "the datagram that arrived")
                got.freeIfNeeded()
                payloads.assertStillTheCallers("sent datagram", payload, SMALL)
                payloads.giveBack(payload)
                payloads.assertAllBack("sent datagram")
            } finally {
                sender.close()
                receiver.close()
            }
        }

    @Test
    fun aDatagramTooLargeIsRefusedAndThePayloadStaysWithTheCaller() =
        runTest {
            val sender = bind()
            val receiver = bind()
            try {
                val payload = payloads.payload(TOO_LARGE)
                assertSame(DatagramSend.Dropped.TooBig, sender.send(receiver.localAddress, payload))
                payloads.assertStillTheCallers("too large", payload, TOO_LARGE)
                payloads.giveBack(payload)
                payloads.assertAllBack("too large")
            } finally {
                sender.close()
                receiver.close()
            }
        }

    @Test
    fun aSendOnAClosedChannelIsRefusedAndThePayloadStaysWithTheCaller() =
        runTest {
            val sender = bind()
            val receiver = bind()
            try {
                sender.close()
                val payload = payloads.payload(SMALL)
                assertSame(DatagramSend.Dropped.Closed, sender.send(receiver.localAddress, payload))
                payloads.assertStillTheCallers("closed channel", payload, SMALL)
                payloads.giveBack(payload)
                payloads.assertAllBack("closed channel")
            } finally {
                receiver.close()
            }
        }

    @Test
    fun aSendByACallerCancelledBeforeItLeavesThePayloadWithTheCaller() =
        runTest {
            val sender = bind()
            val receiver = bind()
            try {
                val payload = payloads.payload(SMALL)
                val caller = Job().apply { cancel() }
                // Whether the send ran (it never waits) or was cut short by the cancellation, the payload was only lent.
                runCatching { withContext(caller) { sender.send(receiver.localAddress, payload) } }.exceptionOrNull()
                payloads.assertStillTheCallers("cancelled caller", payload, SMALL)
                payloads.giveBack(payload)
                payloads.assertAllBack("cancelled caller")
            } finally {
                sender.close()
                receiver.close()
            }
        }

    private companion object {
        const val SMALL = 64

        /** More than a datagram carries (65,507 bytes over IPv4), so every backend refuses it before the wire. */
        const val TOO_LARGE = 70_000
        val WAIT = 10.seconds
    }
}
