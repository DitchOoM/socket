@file:OptIn(ExperimentalDatagramApi::class)

package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.freeIfNeeded
import com.ditchoom.quic.DatagramOptions
import com.ditchoom.quic.DatagramSend
import com.ditchoom.quic.DatagramSupport
import com.ditchoom.quic.IdleTimeout
import com.ditchoom.quic.NotNow
import com.ditchoom.quic.PeerVerification
import com.ditchoom.quic.PmtuDiscovery
import com.ditchoom.quic.QuicOptions
import com.ditchoom.quic.network
import com.ditchoom.quic.quiche.DatagramRefusal
import com.ditchoom.quic.quiche.QuicDatagramRefused
import com.ditchoom.transport.ApplicationProtocol
import com.ditchoom.transport.ExperimentalDatagramApi
import com.ditchoom.udp.ConnectedDatagramChannel
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * A datagram send over a full send queue is refused at once, typed, and never waits for the queue to drain: the
 * sender that wants room asks for it ([NotNow.QueueFull.awaitRoom]) and is woken once the queue has drained.
 */
class CoreDatagramFullQueueTests {
    private val options =
        QuicOptions(
            applicationProtocols = listOf(ApplicationProtocol("test")),
            peerVerification = PeerVerification.Skipped,
            idleTimeout = IdleTimeout.After(30.seconds),
            pmtuDiscovery = PmtuDiscovery.Off,
            datagrams = DatagramSupport.Enabled(DatagramOptions(sendQueueLen = DEPTH)),
        )

    @Test
    fun aSendOverAFullQueueIsRefusedAtOnceAndRoomIsAwaitedNotPolled() =
        VirtualPair.with(options) { pair ->
            pair.accept()
            val channel = pair.client.connection.coreDatagrams
            val payload = payloadOf(SMALL)
            // The loop does not run while the test sends, so nothing drains the queue it fills.
            repeat(DEPTH) { assertSame(DatagramSend.Sent, channel.send(payload), "send $it") }

            val suspended =
                async(start = CoroutineStart.UNDISPATCHED) { runCatching { (channel as ConnectedDatagramChannel).send(payload) } }
            assertTrue(suspended.isCompleted, "the send did not park for a queue that cannot drain while it waits")
            val refusal = assertIs<QuicDatagramRefused>(suspended.await().exceptionOrNull())
            assertEquals(DatagramRefusal.QueueFull, refusal.refusal)

            val full = assertIs<NotNow.QueueFull>(channel.send(payload))
            val waiting = async(start = CoroutineStart.UNDISPATCHED) { full.awaitRoom() }
            pair.runFor(100.milliseconds)
            assertTrue(waiting.isCompleted, "the drained queue woke the waiter")
            assertSame(DatagramSend.Sent, channel.send(payload), "the room the waiter was woken for is there")
            payload.freeIfNeeded()
        }

    private fun payloadOf(size: Int): PlatformBuffer =
        BufferFactory.network().allocate(size.bytes).apply {
            repeat(size) { writeByte(it.toByte()) }
            resetForRead()
        }

    private companion object {
        const val DEPTH = 64
        const val SMALL = 64
    }
}
