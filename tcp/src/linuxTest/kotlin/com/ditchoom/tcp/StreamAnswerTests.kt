package com.ditchoom.tcp

import com.ditchoom.tcp.linux.socket_bio_asks_again
import kotlinx.cinterop.ExperimentalForeignApi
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
import kotlin.test.assertTrue

/** Which errnos of a send or a receive mean "again", and that every other one is an end that keeps its errno. */
@OptIn(ExperimentalForeignApi::class)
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

    @Test
    fun aDrainGoesOnAfterAnAnswerThatAsksAgain() {
        for (errno in listOf(EAGAIN, EINTR, ENOBUFS, ENOMEM)) assertEquals<Dropped>(Dropped.Nothing, droppedOf(-errno), "errno $errno")
        for (result in listOf(0, -ECONNRESET, -EBADF)) assertEquals<Dropped>(Dropped.Over, droppedOf(result), "result $result")
        assertEquals(7, assertIs<Dropped.Bytes>(droppedOf(7)).count)
    }

    @Test
    fun theTlsSocketAsksAgainWhereAPlainOneDoes() {
        for (errno in listOf(EAGAIN, EWOULDBLOCK, EINTR, ENOBUFS, ENOMEM)) assertTrue(socket_bio_asks_again(errno) != 0, "errno $errno")
        for (errno in listOf(EPIPE, ECONNRESET, ETIMEDOUT, EBADF)) assertEquals(0, socket_bio_asks_again(errno), "errno $errno")
    }

    /** The first call that moves nothing waits for the socket; one that moves nothing after the socket said it is ready pauses, longer each time. */
    @Test
    fun aTlsCallThatMovesNothingAlthoughTheSocketIsReadyPauses() {
        var turns = TlsTurns.Start
        val steps =
            listOf(true, false, false, false, true, false, false).map { moved ->
                turns = turns.again(moved)
                turns.pauseStep
            }
        assertEquals(listOf(TlsTurns.NO_PAUSE, TlsTurns.NO_PAUSE, 0, 1, TlsTurns.NO_PAUSE, TlsTurns.NO_PAUSE, 0), steps)
    }
}
