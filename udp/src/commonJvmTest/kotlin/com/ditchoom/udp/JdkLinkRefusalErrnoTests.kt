@file:OptIn(InternalIoApi::class)

package com.ditchoom.udp

import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.JdkErrnoTable
import com.ditchoom.io.datagram.DatagramRefusal
import java.io.IOException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertSame
import kotlin.test.assertTrue

/** A send error is told by its errno where the host's table can read it, not by English words a translated libc does not use. */
class JdkLinkRefusalErrnoTests {
    private val french =
        JdkErrnoTable.Built(
            arrayOf("Ressource temporairement indisponible", "Message trop long", "Pas de tampon disponible"),
            UdpErrnos.LINUX,
        )

    @Test
    fun aTranslatedNoBufferSpaceIsNoBuffersAndNotAFullSocket() {
        assertSame(DatagramRefusal.NoBuffers, refusalOf(IOException("Pas de tampon disponible"), 0, french))
    }

    @Test
    fun aTranslatedTryAgainIsAFullSocket() {
        assertSame(DatagramRefusal.WouldBlock, refusalOf(IOException("Ressource temporairement indisponible"), 0, french))
    }

    @Test
    fun aTranslatedMessageTooLongIsTooLargeAndNamesNoLimitItDoesNotKnow() {
        assertSame(DatagramRefusal.TooLarge.LimitUnknown, refusalOf(IOException("Message trop long"), 0, french))
        assertTrue(refusalOf(IOException("Message trop long"), 1200, french) is DatagramRefusal.TooLarge.Over)
    }

    @Test
    fun withoutATableTheEnglishWordsStillTellThem() {
        assertSame(DatagramRefusal.NoBuffers, refusalOf(IOException("No buffer space available"), 0, JdkErrnoTable.NotLocalized))
        assertSame(DatagramRefusal.WouldBlock, refusalOf(IOException("Resource temporarily unavailable"), 0, JdkErrnoTable.NotLocalized))
    }

    @Test
    fun theHostTableReadsItsOwnLibcsTexts() {
        val table = HostErrnoTable.current
        if (System.getProperty("os.name") != "Linux") {
            assertEquals(JdkErrnoTable.NotLocalized, table)
        } else {
            assertTrue(table is JdkErrnoTable.Built, "qn_strerror gave no table on Linux: $table")
        }
    }
}
