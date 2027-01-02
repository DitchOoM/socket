@file:OptIn(InternalIoApi::class, InternalSocketApi::class, com.ditchoom.sansio.ExperimentalSansIoApi::class)

package com.ditchoom.udp

import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.datagram.LinkClosed
import com.ditchoom.io.datagram.LinkWaits
import com.ditchoom.transport.InternalSocketApi
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertSame
import kotlin.test.assertTrue

/**
 * A close from a thread that is not the loop's leaves the JDK channel to the loop (nightly of alpha21: a loop thread blocked on the JDK
 * channel's state lock that a worker held inside `close`). The JDK holds that lock across the work of a close (a group's membership drop
 * among it), and a loop that reads, sends or registers on the channel takes it first.
 */
internal class JdkLinkCloseOnLoopTests {
    private class Seat : LinkSeat {
        var told = 0

        override fun linkClosed() {
            told++
        }

        override fun socketLeaves() = Unit

        override fun socketCame() = Unit
    }

    @Test
    fun aCloseOfAWatchedLinkTellsTheLoopAndTheLoopClosesTheChannelWhenItLetsGo() {
        val opened = openOn(JdkDatagramEngine(), specOf(loopback4()))
        val link = opened.link as JdkDatagramLink
        val channel = (link.waits as LinkWaits.Channel).channel.channel()
        val seat = Seat()
        assertSame(Seating.Taken, link.seated(seat))

        // The forced order: the loop is a party of the link, so it is inside when the caller's thread closes.
        val closer = Thread { assertSame(LinkClosed.Closed, link.close()) }
        closer.start()
        closer.join()

        assertEquals(1, seat.told, "the loop is told that the link was closed")
        assertTrue(channel.isOpen, "the channel is the loop's to close: the closer's thread did not take the JDK's locks")

        // The loop has its poller let go of the socket, then says so: the last party out closes the channel, on the loop's thread.
        link.unseated()
        assertTrue(!channel.isOpen, "the loop closed the channel when it let go")
    }

    @Test
    fun aCloseOfALinkNoLoopWatchesClosesTheChannelAtOnce() {
        val opened = openOn(JdkDatagramEngine(), specOf(loopback4()))
        val link = opened.link as JdkDatagramLink
        val channel = (link.waits as LinkWaits.Channel).channel.channel()
        assertSame(LinkClosed.Closed, link.close())
        assertTrue(!channel.isOpen)
        assertSame(LinkClosed.Closed, link.close(), "a second close is harmless")
    }
}
