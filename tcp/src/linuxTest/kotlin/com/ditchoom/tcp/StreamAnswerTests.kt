package com.ditchoom.tcp

import platform.posix.EAGAIN
import platform.posix.EBADF
import platform.posix.ECANCELED
import platform.posix.ECONNABORTED
import platform.posix.ECONNRESET
import platform.posix.EFAULT
import platform.posix.EHOSTUNREACH
import platform.posix.EINTR
import platform.posix.EINVAL
import platform.posix.ENETUNREACH
import platform.posix.ENOBUFS
import platform.posix.ENOMEM
import platform.posix.ENOTCONN
import platform.posix.EPIPE
import platform.posix.ETIMEDOUT
import platform.posix.EWOULDBLOCK
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs

/** Which errnos of a send or a receive mean "again", and that every other one is an end that keeps its errno. */
class StreamAnswerTests {
    @Test
    fun noRoomAnInterruptionAndAShortageAreAskedAgain() {
        assertEquals<StreamAnswer>(StreamAnswer.Again.NotReady, StreamAnswer.of(EAGAIN))
        assertEquals<StreamAnswer>(StreamAnswer.Again.NotReady, StreamAnswer.of(EWOULDBLOCK))
        assertEquals<StreamAnswer>(StreamAnswer.Again.Interrupted, StreamAnswer.of(EINTR))
        assertEquals<StreamAnswer>(StreamAnswer.Again.Shortage, StreamAnswer.of(ENOBUFS))
        assertEquals<StreamAnswer>(StreamAnswer.Again.Shortage, StreamAnswer.of(ENOMEM))
    }

    @Test
    fun everyOtherErrnoEndsTheCallAndIsKept() {
        val ends =
            listOf(EPIPE, ECONNRESET, ECONNABORTED, ETIMEDOUT, ENETUNREACH, EHOSTUNREACH, ENOTCONN, EBADF, ECANCELED, EINVAL, EFAULT, 999)
        for (errno in ends) assertEquals(errno, assertIs<StreamAnswer.Ended>(StreamAnswer.of(errno)).errno)
    }

    @Test
    fun aPauseDoublesAndStaysBounded() {
        assertEquals(listOf(2L, 4L, 8L, 16L, 32L, 64L, 100L, 100L), (0..7).map(::pauseMillis))
        assertEquals(100L, pauseMillis(Int.MAX_VALUE))
    }
}
