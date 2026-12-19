@file:OptIn(InternalIoApi::class, InternalDatagramLoopApi::class, InternalSocketApi::class)

package com.ditchoom.udp

import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.datagram.DatagramLink
import com.ditchoom.io.datagram.EcnMark
import com.ditchoom.io.datagram.LinkWaits
import com.ditchoom.io.datagram.SendWait
import com.ditchoom.transport.InternalSocketApi
import java.nio.channels.SelectionKey
import java.nio.channels.Selector
import kotlin.concurrent.thread
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertSame
import kotlin.test.assertTrue

internal actual fun onAnotherThread(block: () -> Unit) {
    thread { block() }.join()
}

/** The JDK engine on real loopback sockets: the contract every engine meets, and what only a JDK channel has. */
internal class JdkDatagramEngineTests : SocketLinkContract() {
    override val engine = JdkDatagramEngine()

    // The JDK's channel reads no TOS: every mark is the platform's "cannot say".
    override fun reportedMark(sent: EcnMark): EcnMark = EcnMark.Unknown

    override val portUnreachable: PortUnreachableReport =
        if (System
                .getProperty(
                    "os.name",
                ).lowercase()
                .contains("windows")
        ) {
            PortUnreachableReport.OnARead
        } else {
            PortUnreachableReport.OnTheNextSend
        }

    override fun assertWaits(link: DatagramLink) {
        assertIs<LinkWaits.Channel>(link.waits)
    }

    @Test
    fun theChannelAWriteWaitWatchesIsWritableWhileTheSocketHasRoom() =
        tidy {
            val a = rig()
            val waits = a.link.waits as LinkWaits.Channel
            val selector = Selector.open()
            try {
                selectableOf(waits.channel).register(selector, SelectionKey.OP_WRITE)
                assertEquals(1, selector.select(30_000))
            } finally {
                selector.close()
            }
            assertSame(SendWait.Open, a.link.sendWait)
        }

    @Test
    fun aReopenedLinkClosesItsOldChannelAndHoldsANewOne() =
        tidy {
            val a = rig()
            val firstChannel = (a.link.waits as LinkWaits.Channel).channel.channel()
            assertSame(Reopened.SameEndpoint, a.reopen())
            val secondChannel = (a.link.waits as LinkWaits.Channel).channel.channel()
            assertTrue(firstChannel !== secondChannel && !firstChannel.isOpen && secondChannel.isOpen)
        }
}
