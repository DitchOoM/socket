package com.ditchoom.soak

import com.ditchoom.outcome.End
import com.ditchoom.outcome.EndCode
import com.ditchoom.outcome.PeerReason
import com.ditchoom.outcome.RawCode
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class JudgingTest {
    private val noError = End.PeerClosed(RawCode(0), PeerReason.None)
    private val windows = listOf(BounceWindow("quicB", 1_000, 1_500), BounceWindow("tcp", 5_000, 5_400))

    @Test
    fun aWindowIsParsedWithItsEndOrStillOpen() {
        val done = Judging.parseWindow("quicB 1000 1500")!!
        assertEquals(1_000L, done.startMs)
        assertEquals(1_500L, done.endMs)
        assertEquals(BounceWindow.OPEN, Judging.parseWindow("quicB 1000 -")!!.endMs)
        assertNull(Judging.parseWindow("quicB 1000"))
        assertNull(Judging.parseWindow("quicB x y"))
    }

    @Test
    fun onlyAPeerCloseWithCodeZeroIsNoError() {
        assertTrue(Judging.isPeerClosedNoError(noError))
        assertFalse(Judging.isPeerClosedNoError(End.PeerClosed(RawCode(7), PeerReason.None)))
        assertFalse(Judging.isPeerClosedNoError(End.PeerReset(RawCode(0))))
        assertFalse(Judging.isPeerClosedNoError(End.PeerClosed(EndCode.None, PeerReason.None)))
        assertFalse(Judging.isPeerClosedNoError(End.PeerFinished))
        assertFalse(Judging.isPeerClosedNoError(null))
    }

    @Test
    fun anEndInsideTheWindowIsExpected() {
        assertTrue(Judging.isExpectedRestartClose("quicB", noError, 1_200, windows))
    }

    @Test
    fun theEdgesOfTheWindow() {
        // the start is the first moment; nothing before it is explained
        assertTrue(Judging.isExpectedRestartClose("quicB", noError, 1_000, windows))
        assertFalse(Judging.isExpectedRestartClose("quicB", noError, 999, windows))
        // after the end only the notice time is allowed
        assertTrue(Judging.isExpectedRestartClose("quicB", noError, 1_500 + Judging.NOTICE_AFTER_RESTART_MS, windows))
        assertFalse(Judging.isExpectedRestartClose("quicB", noError, 1_501 + Judging.NOTICE_AFTER_RESTART_MS, windows))
    }

    @Test
    fun aRestartThatIsStillRunningExplainsEveryLaterEnd() {
        val open = listOf(BounceWindow("quicB", 1_000, BounceWindow.OPEN))
        assertTrue(Judging.isExpectedRestartClose("quicB", noError, 9_999_999, open))
        assertFalse(Judging.isExpectedRestartClose("quicB", noError, 999, open))
    }

    @Test
    fun theSameEndOutsideAnyWindowOrOnAnotherListenerStaysAFailure() {
        assertFalse(Judging.isExpectedRestartClose("quicB", noError, 50_000, windows))
        assertFalse(Judging.isExpectedRestartClose("quic", noError, 1_200, windows))
        assertFalse(Judging.isExpectedRestartClose("quicB", noError, 5_100, windows))
    }

    @Test
    fun anotherEndInsideTheWindowStaysAFailure() {
        assertFalse(Judging.isExpectedRestartClose("quicB", End.PeerReset(RawCode(7)), 1_200, windows))
        assertFalse(Judging.isExpectedRestartClose("quicB", End.PeerClosed(RawCode(10), PeerReason.None), 1_200, windows))
        assertFalse(Judging.isExpectedRestartClose("quicB", null, 1_200, windows))
    }

    @Test
    fun aLostResetIsNamedOnlyWhenEveryConditionHolds() {
        val orphan = listOf("49533->39102")
        assertTrue(Judging.resetLostBySystem(true, true, Variant.ABORT, orphan))
        assertTrue(Judging.resetLostBySystem(true, true, Variant.THROW, orphan))
        assertFalse(Judging.resetLostBySystem(false, true, Variant.ABORT, orphan), "Linux")
        assertFalse(Judging.resetLostBySystem(true, false, Variant.ABORT, orphan), "not a server-ends link")
        assertFalse(Judging.resetLostBySystem(true, true, Variant.CLOSE, orphan))
        assertFalse(Judging.resetLostBySystem(true, true, Variant.DOUBLE_CLOSE, orphan))
        assertFalse(Judging.resetLostBySystem(true, true, Variant.ABORT, emptyList()), "the kernel holds no client end")
    }

    @Test
    fun aClientResetLostIsNamedOnlyForALinkThatAnnouncedIt() {
        val orphan = listOf("39102<-49533")
        val announced = F_ANY_END or F_EXPECT_RESET
        assertTrue(Judging.clientResetLostBySystem(true, Plan.SINK, announced, orphan))
        assertFalse(Judging.clientResetLostBySystem(false, Plan.SINK, announced, orphan), "Linux")
        assertFalse(Judging.clientResetLostBySystem(true, Plan.SINK, F_EXPECT_BYE, orphan), "a graceful link gone idle")
        assertFalse(Judging.clientResetLostBySystem(true, Plan.SINK, F_EXPECT_BYE or F_EXPECT_RESET, orphan), "it also expected a BYE")
        assertFalse(Judging.clientResetLostBySystem(true, Plan.SINK, F_ANY_END, orphan), "no reset announced")
        assertFalse(Judging.clientResetLostBySystem(true, Plan.ECHO, announced, orphan), "not a SINK link")
        assertFalse(Judging.clientResetLostBySystem(true, Plan.SINK, announced, emptyList()), "the kernel holds no server end")
    }

    @Test
    fun anAbortBeforeTheFirstEchoNeedsAResetEnd() {
        assertTrue(Judging.isAbortBeforeFirstEcho(Variant.ABORT, End.PeerReset(EndCode.None)))
        assertFalse(Judging.isAbortBeforeFirstEcho(Variant.THROW, End.PeerReset(EndCode.None)))
        assertFalse(Judging.isAbortBeforeFirstEcho(Variant.CLOSE, End.PeerReset(EndCode.None)))
        assertFalse(Judging.isAbortBeforeFirstEcho(Variant.ABORT, End.PeerFinished))
        assertFalse(Judging.isAbortBeforeFirstEcho(Variant.ABORT, null))
    }

    @Test
    fun restartEndsAreJudgedAgainstTheList() {
        val before = Failures.total()
        RestartEnds.add("quicB", "ECHO", noError, "inside")
        RestartEnds.add("quicB", "ECHO", noError, "outside")
        // both were stamped now; one list covers now, the other does not
        val now = System.currentTimeMillis()
        RestartEnds.judge(listOf(BounceWindow("quicB", now - 10_000, BounceWindow.OPEN)), Long.MAX_VALUE)
        assertEquals(before, Failures.total())
        assertEquals(2L, Expected.all()["QuicRestartClosed.quicB.ECHO"])
        RestartEnds.add("quicB", "STREAM_END", noError, "no window")
        RestartEnds.judge(emptyList(), Long.MAX_VALUE)
        assertEquals(before + 1, Failures.total())
    }

    private val listing =
        listOf(
            "Proto Recv-Q Send-Q  Local Address          Foreign Address        (state)",
            "tcp4       0      0  127.0.0.1.39101        *.*                    LISTEN",
            "tcp4       0      0  127.0.0.1.39102        *.*                    LISTEN",
            "tcp4       0      0  127.0.0.1.50111        127.0.0.1.39101        ESTABLISHED",
            "udp4       0      0  *.5353                 *.*",
        )

    @Test
    fun theKernelListIsReadableOnlyWhenItShowsOurOwnListeners() {
        assertEquals(setOf("39101", "39102"), KernelView.listeningPorts(listing))
        assertTrue(KernelView.showsAllListening(listing, setOf("39101", "39102")))
        assertFalse(KernelView.showsAllListening(listing, setOf("39101", "39102", "39999")))
        // the list a blind shell gets: only the header and other protocols
        val blind = listOf(listing.first(), listing.last())
        assertTrue(KernelView.listeningPorts(blind).isEmpty())
        assertFalse(KernelView.showsAllListening(blind, setOf("39101", "39102")))
        assertFalse(KernelView.showsAllListening(emptyList(), setOf("39101")))
        assertFalse(KernelView.showsAllListening(listing, emptySet()))
    }
}
