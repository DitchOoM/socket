package com.ditchoom.soak

import com.ditchoom.outcome.DeadlinePassed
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
        assertFalse(Judging.resetLostBySystem(true, true, Variant.THROW, orphan), "a throw ends with a graceful close")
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

    @Test
    fun aTcpResetIsExplainedOnlyInsideARestartOfThatListener() {
        val reset = End.PeerReset(EndCode.None)
        val now = System.currentTimeMillis()
        val open = listOf(BounceWindow("tcp", now - 10_000, BounceWindow.OPEN))
        assertTrue(Judging.isExpectedTcpRestartReset("tcp", reset, now, open))
        assertFalse(Judging.isExpectedTcpRestartReset("tcp", reset, now - 20_000, open), "before the restart began")
        assertFalse(Judging.isExpectedTcpRestartReset("tls", reset, now, open), "another listener's restart")
        assertFalse(
            Judging.isExpectedTcpRestartReset("quicB", reset, now, listOf(BounceWindow("quicB", now - 10_000, BounceWindow.OPEN))),
            "QUIC",
        )
        assertFalse(Judging.isExpectedTcpRestartReset("tcp", End.PeerFinished, now, open), "a FIN")
        assertFalse(Judging.isExpectedTcpRestartReset("tcp", null, now, open), "no end")
        assertFalse(
            Judging.isExpectedTcpRestartReset("tcp", reset, now + 100_000, listOf(BounceWindow("tcp", now - 10_000, now - 5_000))),
            "after the notice time",
        )
    }

    @Test
    fun aSilentLinkResetInsideARestartIsCountedAndOutsideItIsAFailure() {
        val before = Failures.total()
        val reset = End.PeerReset(EndCode.None)
        RestartEnds.add("tcp", "SILENT_CLIENT", reset, "inside")
        RestartEnds.add("tcp", "SILENT_SERVER", DeadlinePassed(0L), "a deadline is never a restart's effect")
        val now = System.currentTimeMillis()
        RestartEnds.judge(listOf(BounceWindow("tcp", now - 10_000, BounceWindow.OPEN)), Long.MAX_VALUE)
        assertEquals(before + 1, Failures.total())
        assertEquals(1L, Expected.all()["TcpRestartReset.tcp.SILENT_CLIENT"])
        RestartEnds.add("tcp", "SILENT_CLIENT", reset, "no window")
        RestartEnds.judge(emptyList(), Long.MAX_VALUE)
        assertEquals(before + 2, Failures.total())
    }

    private val listing =
        listOf(
            "COMMAND   PID USER   FD   TYPE DEVICE SIZE/OFF NODE NAME",
            "java     1001 user   41u  IPv4 0xa1      0t0  TCP 127.0.0.1:39101 (LISTEN)",
            "java     1001 user   42u  IPv4 0xa2      0t0  TCP 127.0.0.1:39102 (LISTEN)",
            "java     1001 user   50u  IPv4 0xa3      0t0  TCP 127.0.0.1:39101->127.0.0.1:50111 (ESTABLISHED)",
            "java     1001 user   51u  IPv4 0xa4      0t0  TCP 127.0.0.1:39101->127.0.0.1:50112 (ESTABLISHED)",
            "java     1001 user   52u  IPv4 0xa5      0t0  TCP 127.0.0.1:39102->127.0.0.1:50113 (ESTABLISHED)",
            "java     1002 user   60u  IPv4 0xb1      0t0  TCP 127.0.0.1:50111->127.0.0.1:39101 (ESTABLISHED)",
            "java     1002 user   61u  IPv4 0xb3      0t0  TCP 127.0.0.1:50114->127.0.0.1:39101 (ESTABLISHED)",
            "java     1002 user   62u  IPv6 0xb4      0t0  TCP [::1]:50115->[::1]:39102 (ESTABLISHED)",
        )

    @Test
    fun theSocketsAreParsedWithTheirPorts() {
        val socks = KernelView.parse(listing)
        assertEquals(8, socks.size)
        assertEquals("39101", socks[0].localPort)
        assertNull(socks[0].remote)
        assertEquals("50111", socks[2].remotePort)
        assertEquals("39102", socks[7].remotePort)
    }

    @Test
    fun theKernelListIsReadableOnlyWhenItShowsOurOwnListeners() {
        val socks = KernelView.parse(listing)
        assertEquals(setOf("39101", "39102"), KernelView.listeningPorts(socks))
        assertTrue(KernelView.showsAllListening(socks, setOf("39101", "39102")))
        assertFalse(KernelView.showsAllListening(socks, setOf("39101", "39102", "39999")))
        // what a blind shell gets: the header only
        val blind = KernelView.parse(listing.take(1))
        assertTrue(KernelView.listeningPorts(blind).isEmpty())
        assertFalse(KernelView.showsAllListening(blind, setOf("39101", "39102")))
        assertFalse(KernelView.showsAllListening(emptyList(), setOf("39101")))
        assertFalse(KernelView.showsAllListening(socks, emptySet()))
    }

    @Test
    fun anOrphanIsAnEstablishedEndWhoseMirrorNoProcessHolds() {
        val socks = KernelView.parse(listing)
        // 50114 has no server end; 50112 has a server end and no client end; 50113 and the IPv6 pair are partly missing too
        assertEquals(listOf("50114->39101"), KernelView.clientOrphans(socks, "39101"))
        assertEquals(listOf("39101<-50112"), KernelView.serverOrphans(socks, "39101"))
        assertEquals(listOf("39102<-50113"), KernelView.serverOrphans(socks, "39102"))
        assertEquals(listOf("50115->39102"), KernelView.clientOrphans(socks, "39102"))
        // a pair held on both sides is no orphan: drop the stray ends and nothing is left
        val whole = KernelView.parse(listing.filterIndexed { i, _ -> i in listOf(0, 1, 2, 3, 6) })
        assertTrue(KernelView.clientOrphans(whole, "39101").isEmpty())
        assertTrue(KernelView.serverOrphans(whole, "39101").isEmpty())
    }
}
