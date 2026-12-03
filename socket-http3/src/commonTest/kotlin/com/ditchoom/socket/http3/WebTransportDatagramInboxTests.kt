package com.ditchoom.socket.http3

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Default
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertSame
import kotlin.test.assertTrue

/** The inbox's two sides of a session ending while the demux routes to it, forced one after the other. */
class WebTransportDatagramInboxTests {
    private fun copy(): DatagramCopy = DatagramCopy(BufferFactory.Default.allocate(1))

    private val bound2 = (DatagramQueueBound.of(2) as DatagramQueueBoundOf.Made).bound

    @Test
    fun anOfferThatLandsAfterTheCloseIsReleasedAndRefusedNotStranded() {
        val inbox = DatagramInbox(bound2)
        inbox.close()
        val late = copy()
        assertSame(InboxOffer.Closed, inbox.offer(late))
        assertTrue(late.isReleased)
        assertSame(Taken.Closed, inbox.take())
    }

    @Test
    fun aCloseAfterTheOffersReleasesWhatWasQueuedAndCountsNoDropForIt() {
        val inbox = DatagramInbox(bound2)
        val queued = listOf(copy(), copy())
        queued.forEach { assertSame(InboxOffer.Queued, inbox.offer(it)) }
        inbox.close()
        assertTrue(queued.all { it.isReleased })
        assertEquals(0, inbox.dropped)
    }

    @Test
    fun aFullInboxReleasesAndCountsItsOldestAndAReleaseIsOnce() {
        val inbox = DatagramInbox(bound2)
        val oldest = copy()
        inbox.offer(oldest)
        inbox.offer(copy())
        inbox.offer(copy())
        assertTrue(oldest.isReleased)
        assertEquals(1, inbox.dropped)
        val taken = assertIs<Taken.Datagram>(inbox.take()).copy
        taken.release()
        taken.release()
        assertTrue(taken.isReleased)
    }

    @Test
    fun aBoundUnderOneDoesNotConstruct() {
        assertEquals(0, assertIs<DatagramQueueBoundOf.NotPositive>(DatagramQueueBound.of(0)).asked)
    }
}
