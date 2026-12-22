@file:OptIn(
    kotlinx.cinterop.ExperimentalForeignApi::class,
    com.ditchoom.transport.InternalSocketApi::class,
    com.ditchoom.sansio.ExperimentalSansIoApi::class,
)

package com.ditchoom.tcp

import com.ditchoom.sansio.Where
import com.ditchoom.transport.NotAccepted
import com.ditchoom.transport.TransportFailure
import platform.posix.EAGAIN
import platform.posix.ECONNABORTED
import platform.posix.EHOSTDOWN
import platform.posix.EINTR
import platform.posix.EMFILE
import platform.posix.ENETDOWN
import platform.posix.ENFILE
import platform.posix.ENOBUFS
import platform.posix.ENOMEM
import platform.posix.ENONET
import platform.posix.EPERM
import platform.posix.EPROTO
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

/**
 * An accept that dropped one queued connection (ECONNABORTED, EPROTO, ENETDOWN, EHOSTDOWN, ENONET) keeps accepting, and the observer is
 * told, with the code. Red before: the listener returned "none ready" and nobody was told.
 */
class LinuxDroppedAcceptTests {
    @Test
    fun theDroppedConnectionErrnosAreTheFiveAcceptListsAsPendingNetworkErrors() {
        assertEquals(setOf(ECONNABORTED, EPROTO, ENETDOWN, EHOSTDOWN, ENONET, EPERM), DROPPED_ACCEPTS)
        assertEquals(setOf(EMFILE, ENFILE, ENOBUFS, ENOMEM), ACCEPT_SHORTAGES)
        // "None ready" and an interrupted call are not drops.
        assertFalse(EAGAIN in DROPPED_ACCEPTS)
        assertFalse(EINTR in DROPPED_ACCEPTS)
    }

    @Test
    fun eachDroppedConnectionIsReportedWithItsCodeAndTheListenersPort() {
        for (code in DROPPED_ACCEPTS) {
            val fact = droppedAcceptFact(code, serverPort = 4321)
            val why = assertIs<NotAccepted>(fact.failure, "errno $code").why
            assertTrue("errno=$code" in why.description, "the report names the code $code: ${why.description}")
            assertEquals(Where.Server(4321), fact.at)
        }
    }

    @Test
    fun aConnectionTheNetworkAbortedIsTheResetLeafAndTheOthersArePlatformFailuresWithTheirCode() {
        assertIs<TransportFailure.Closed.ConnectionReset>(assertIs<NotAccepted>(droppedAcceptFact(ECONNABORTED, 1).failure).why)
        for (code in listOf(EPROTO, ENETDOWN, EHOSTDOWN, ENONET, EPERM)) {
            assertIs<TransportFailure.Io>(assertIs<NotAccepted>(droppedAcceptFact(code, 1).failure).why, "errno $code")
        }
    }
}
