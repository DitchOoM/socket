@file:OptIn(InternalIoApi::class, ExperimentalIoApi::class)

package com.ditchoom.udp

import com.ditchoom.io.ExperimentalIoApi
import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.datagram.DatagramCloseReason
import platform.posix.EBADF
import platform.posix.ECONNABORTED
import platform.posix.ECONNREFUSED
import platform.posix.ENOTCONN
import platform.posix.EPIPE
import platform.posix.ESHUTDOWN
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs

/**
 * What the native engines (Apple's POSIX channel, Linux's ring channel) tell an owner after a failed read, from the errno's own number:
 * the errnos of a socket that cannot come back end it as taken by the system, on every native platform and not on Apple alone.
 */
class PosixReadDecisionTests {
    @Test
    fun everyErrnoOfASocketThatCannotComeBackEndsItAsTakenBySystem() {
        for (code in listOf(ECONNABORTED, ENOTCONN, ESHUTDOWN, EPIPE)) {
            val ends = assertIs<ReadSays.Ends>(posixReadRefusal(code).onARead(), "errno $code")
            assertEquals(DatagramCloseReason.TakenBySystem, ends.closeReason(-code), "errno $code")
        }
    }

    @Test
    fun aSocketThatIsClosedEndsWithItsErrnoAndAPathsAnswerLeavesItOpen() {
        val closed = assertIs<ReadSays.Ends>(posixReadRefusal(EBADF).onARead())
        assertEquals(DatagramCloseReason.OsError(-EBADF), closed.closeReason(-EBADF))
        assertIs<ReadSays.Notice>(posixReadRefusal(ECONNREFUSED).onARead())
    }
}
