@file:OptIn(ExperimentalDatagramApi::class)

package com.ditchoom.udp

import com.ditchoom.address.BindTo
import com.ditchoom.address.IpAddress
import com.ditchoom.address.LocalPort
import com.ditchoom.buffer.freeIfNeeded
import com.ditchoom.leakkit.CallerPayloads
import com.ditchoom.transport.ExperimentalDatagramApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.time.Duration.Companion.seconds

/**
 * The ownership contract of a datagram send ([DatagramSink]), against a pooled payload the caller took from the I/O pool: the sink
 * borrows it for the call and never frees it, whether the datagram was sent, refused (too large, the channel closed) or the caller was
 * cancelled, so the payload is still the caller's afterwards, intact, out of the pool once, and freed once, by the caller. A send never
 * waits on the peer, so there is no cancelled-mid-send case: a caller already cancelled gets its cancellation and its payload.
 */
class SendOwnershipTests {
    private val payloads = CallerPayloads()

    private suspend fun bind(): AddressedDatagramChannel = UdpSocket.bind(BindTo.at(IpAddress("127.0.0.1"), LocalPort.Ephemeral))

    @Test
    fun aSentDatagramLeavesThePayloadWithTheCaller() =
        runTest {
            val sender = bind()
            val receiver = bind()
            try {
                val payload = payloads.payload(SMALL)
                sender.send(payload, to = receiver.localAddress)
                val got = assertIs<DatagramReadResult.Received>(withTimeout(WAIT) { receiver.receive() }).datagram.payload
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
                val refused = assertFailsWith<DatagramSendException> { sender.send(payload, to = receiver.localAddress) }
                assertIs<DatagramSendError.TooLarge>(refused.error)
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
                assertFailsWith<IllegalStateException> { sender.send(payload, to = receiver.localAddress) }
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
                runCatching { withContext(caller) { sender.send(payload, to = receiver.localAddress) } }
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
