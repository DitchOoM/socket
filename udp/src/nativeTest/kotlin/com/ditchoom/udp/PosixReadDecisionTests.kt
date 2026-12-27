@file:OptIn(InternalIoApi::class, ExperimentalIoApi::class)

package com.ditchoom.udp

import com.ditchoom.io.ExperimentalIoApi
import com.ditchoom.io.InternalIoApi
import com.ditchoom.outcome.End
import com.ditchoom.outcome.LossCause
import com.ditchoom.outcome.LossKind
import com.ditchoom.transport.IoFault
import com.ditchoom.transport.PlatformCode
import com.ditchoom.transport.SocketOperation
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
            assertEquals(LossKind.DestroyedByOs, assertIs<End.Lost>(ends.end(PlatformCode.Errno(code))).why, "errno $code")
        }
    }

    @Test
    fun aSocketThatIsClosedEndsWithItsErrnoAndAPathsAnswerLeavesItOpen() {
        val closed = assertIs<ReadSays.Ends>(posixReadRefusal(EBADF).onARead())
        val lost = assertIs<End.Lost>(closed.end(PlatformCode.Errno(EBADF)))
        assertEquals(IoFault.CallRejected(SocketOperation.Read, PlatformCode.Errno(EBADF)), assertIs<LossCause.Failed>(lost.cause).failure)
        assertIs<ReadSays.Notice>(posixReadRefusal(ECONNREFUSED).onARead())
    }
}
