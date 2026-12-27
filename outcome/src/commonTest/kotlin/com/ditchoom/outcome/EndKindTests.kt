package com.ditchoom.outcome

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertSame

@OptIn(InternalOutcomeApi::class)
class EndKindTests {
    @Test
    fun aLossWithNoFailureBehindItIsWhatTheWayItWasLostSays() {
        val other =
            mapOf(
                LossKind.CallSilent to FailureKind.tooSlow,
                LossKind.MessageBoundary to FailureKind.peerBroken,
            )
        val shared = (1..11).map { LossKind(it) }
        for (why in shared + List(32) { LossKind(1 shl it) } + LossKind(-1)) {
            assertEquals(other[why] ?: FailureKind.noConnection, End.Lost(why).kind, "$why")
        }
    }

    /** The numbers of the modules above, whose names this module prints as well. */
    @Test
    fun aLossOfAProtocolSaysMoreThanThatTheLinkIsGoneWhereItKnowsMore() {
        val said =
            listOf(0x9000_6, 0x9000_7, 0x9000_D, 0x9000_E, 0x9001_0, 0x000F_0001, 0x000F_0003)
                .map { "${LossKind(it)}: ${End.Lost(LossKind(it)).kind}" }
        assertEquals(
            listOf(
                "QuicLoss.AccessDenied: NeedsUser(ChangeSystemPolicy)",
                "QuicLoss.ServerCertificateRefused: NotSecure",
                "QuicLoss.LoopStopped: Stopped",
                "QuicLoss.ServerClosedUnsettled: Stopped",
                "QuicLoss.ReadRefused: Unexpected",
                "FileLoss.ReadFailed: Unexpected",
                "FileLoss.CutShort: Unexpected",
            ),
            said,
        )
    }

    /** A TLS alert that nobody proven sent must not say that the server wants another login: anybody on the way can send one. */
    @Test
    fun anAlertNobodyProvenSentIsALostConnection() =
        (0..255).forEach { assertSame(FailureKind.noConnection, End.Lost(LossKind(0x0010_0000 or it)).kind) }

    @Test
    fun aRefusalForGoodSaysSoWhateverItsKind() {
        val end = End.Lost.refusedForGood(LossKind.Other)
        assertSame(FailureKind.loginNeeded, end.kind)
        assertEquals("Failure/End/Broke/Lost(why=Other, refusedForGood)", end.toString())
    }

    @Test
    fun aLossIsOfTheKindOfTheFailureBehindIt() {
        val end = End.Lost(LossKind.Other, LossCause.Failed(TooLarge(2, 1)))
        assertSame(FailureKind.wrongCall, end.kind)
        // A loss behind a loss is the loss it began with, so nothing nests.
        assertSame(end.cause, LossCause.Failed(end))
        assertSame(LossCause.Unnamed, LossCause.Failed(End.Lost(LossKind.Other)))
    }

    /** An error nobody has named ends one link, and the next may do; a file it happened to is not written to again. */
    @Test
    fun anUnnamedErrorIsNoReasonToWriteAFileAgain() {
        val unnamed = LossCause.Failed(End.Threw(IllegalStateException("thrown")))
        assertEquals(true, End.Lost(LossKind.Other, unnamed).anotherLinkMayDo)
        for (loss in 0x000F_0001..0x000F_0003) assertEquals(false, End.Lost(LossKind(loss), unnamed).anotherLinkMayDo, "${LossKind(loss)}")
    }

    @Test
    fun aBoundOfAProtocolIsBrokenByThePeerAndOneOfTheCallerIsTheCallers() {
        assertSame(FailureKind.wrongCall, End.Overrun(Limit.MessageBytes, 1).kind)
        assertSame(FailureKind.peerBroken, End.Overrun(Limit(0x4854_0001), 1).kind)
    }

    @Test
    fun theCodeOfThePeerSaysWhatItMeans() {
        val busy = RawCode.recorded(2, FailureKind.busy)
        assertEquals(RawCode(2), busy)
        assertEquals(FailureKind.busy, End.PeerClosed(busy, PeerReason.None).kind)
        assertEquals(FailureKind.busy, End.PeerReset(busy).kind)
        assertSame(FailureKind.noConnection, End.PeerReset(RawCode(2)).kind)
        assertSame(FailureKind.noConnection, End.PeerReset(EndCode.None).kind)
    }

    @Test
    fun whatThisSideEndedIsStopped() {
        for (end in listOf(End.WeFinished, End.WeClosed(EndCode.None), End.WeReset(EndCode.None))) assertSame(FailureKind.stopped, end.kind)
    }
}
