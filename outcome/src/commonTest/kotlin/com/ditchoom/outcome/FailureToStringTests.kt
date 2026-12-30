package com.ditchoom.outcome

import kotlin.test.Test
import kotlin.test.assertEquals

/** Every leaf prints its full path and its code. */
class FailureToStringTests {
    private object Cancel : WireCode {
        override val wire: Long = 8
        override val name: String = "CANCEL"
    }

    private object Boom : Throwable() {
        override fun toString(): String = "boom"
    }

    private class Sample : End.Violated {
        override val code: WireCode = Cancel
        override val spec: SpecRef = SpecRef("RFC 9113 section 5.4.1")
        override val at: FrameKind = FrameKind(2)
        override val path: String = "H2Violation/Framing/BadSize"
        override val evidence: Evidence = Evidence.None

        override fun toString(): String = render()
    }

    @Test
    fun aCallThatAsksToWait() {
        assertEquals("Failure/DeadlinePassed(bytesTaken=9)", DeadlinePassed(9).toString())
        assertEquals("Failure/Busy(what=PacketIds)", Busy(BusyKind.PacketIds).toString())
    }

    @Test
    fun aCallThatCannotWorkAsItIs() {
        assertEquals("Failure/TooLarge(size=70000, max=65507)", TooLarge(70_000, 65_507).toString())
        assertEquals(
            "Failure/LimitExceeded(which=HeldBytes, asked=9, allowed=4)",
            LimitExceeded(Limit.HeldBytes, 9, 4).toString(),
        )
        assertEquals("Failure/NotNegotiated(feature=Feature(7))", NotNegotiated(Feature(7)).toString())
        assertEquals("Failure/NotEncoded", NotEncoded(Boom).toString())
    }

    @Test
    fun endByPeer() {
        assertEquals("Failure/End/ByPeer/PeerFinished", End.PeerFinished.toString())
        assertEquals(
            "Failure/End/ByPeer/PeerClosed(code=CANCEL(0x8), reason=Text(bye))",
            End.PeerClosed(Cancel, PeerReason.of("bye")).toString(),
        )
        assertEquals("Failure/End/ByPeer/PeerClosed(code=NONE, reason=None)", End.PeerClosed(EndCode.None, PeerReason.None).toString())
        assertEquals("Failure/End/ByPeer/PeerReset(code=NONE)", End.PeerReset(EndCode.None).toString())
        assertEquals("Failure/End/ByPeer/PeerReset(code=CANCEL(0x8))", End.PeerReset(Cancel).toString())
        assertEquals("Failure/End/ByPeer/PeerReset(code=RAW(0x1f))", End.PeerReset(RawCode(31)).toString())
    }

    @Test
    fun endByUs() {
        assertEquals("Failure/End/ByUs/WeFinished", End.WeFinished.toString())
        assertEquals("Failure/End/ByUs/WeClosed(code=CANCEL(0x8))", End.WeClosed(Cancel).toString())
        assertEquals("Failure/End/ByUs/WeClosed(code=NONE)", End.WeClosed(EndCode.None).toString())
        assertEquals("Failure/End/ByUs/WeReset(code=NONE)", End.WeReset(EndCode.None).toString())
    }

    @Test
    fun endBroke() {
        assertEquals("Failure/End/Broke/Lost(why=IdleTimeout)", End.Lost(LossKind.IdleTimeout).toString())
        assertEquals(
            "Failure/End/Broke/Lost(why=Other, cause=Failure/Busy(what=Queue))",
            End.Lost(LossKind.Other, LossCause.Failed(Busy(BusyKind.Queue))).toString(),
        )
        assertEquals(
            "Failure/End/Broke/Truncated(at=FrameKind(2), expectedBytes=10, receivedBytes=4)",
            End.Truncated(FrameKind(2), 10, 4).toString(),
        )
        assertEquals("Failure/End/Broke/Overrun(which=MessageBytes, bound=100)", End.Overrun(Limit.MessageBytes, 100).toString())
        val bug = IllegalStateException("bug")
        assertEquals("Failure/End/Broke/Threw(cause=IllegalStateException)", End.Threw(bug).toString())
        assertEquals("HandshakeUnanswered", LossKind.HandshakeUnanswered.toString())
        assertEquals(
            "Failure/End/Broke/Violated/H2Violation/Framing/BadSize(code=CANCEL(0x8), spec=RFC 9113 section 5.4.1, at=FrameKind(2), evidence=Evidence(size=0))",
            Sample().toString(),
        )
    }

    @Test
    fun unknownKindsPrintTheirNumber() = assertEquals("BusyKind(99)", BusyKind(99).toString())

    /** A name where it is known, and the protocol's letters where it is not: never the whole id as one number. */
    @Test
    fun aLimitABusyKindAndAFeatureOfAProtocolPrintTheirNames() {
        assertEquals("Failure/End/Broke/Overrun(which=HttpLimit.HeadBytes, bound=65536)", End.Overrun(Limit(0x4854_0001), 65536).toString())
        assertEquals("Failure/Busy(what=HttpBusy.Streams)", Busy(BusyKind(0x4854_0002)).toString())
        assertEquals("Failure/NotNegotiated(feature=QuicFeatures.Datagrams)", NotNegotiated(Feature(0x5155_0001)).toString())
        assertEquals("Limit(MQ:3)", Limit(0x4D51_0003).toString())
        assertEquals("Limit(0x1:3)", Limit(0x0001_0003).toString())
    }

    /** A log line of an application says what happened, never a number it would have to look up. */
    @Test
    fun aLossOfAProtocolPrintsItsNameAndAnUnknownOneSaysThatItIsUnknown() {
        assertEquals("Failure/End/Broke/Lost(why=QuicLoss.NoUsablePath)", End.Lost(LossKind(589827)).toString())
        assertEquals("TLS alert unknown_ca", LossKind(0x0010_0030).toString())
        assertEquals("TLS alert 99, which no RFC lists", LossKind(0x0010_0063).toString())
        assertEquals("a loss this version has no name for (0x63)", LossKind(99).toString())
    }

    @Test
    fun aPeersLongReasonIsCutAndSaysSo() {
        val reason = PeerReason.of("x".repeat(PeerReason.MAX_CHARS + 5))
        assertEquals("Text(${"x".repeat(PeerReason.MAX_CHARS)}..., originalLength=${PeerReason.MAX_CHARS + 5})", reason.toString())
        assertEquals("None", PeerReason.of("").toString())
    }

    private object CloseCode : WireCode {
        override val wire: Long = 1007
        override val name: String = "InvalidPayload"
        override val written: CodeBase get() = CodeBase.Decimal
    }

    @Test
    fun aCodeIsWrittenInTheBaseItsProtocolWritesIt() {
        assertEquals("CANCEL(0x8)", Cancel.describe())
        assertEquals("InvalidPayload(1007)", CloseCode.describe())
        assertEquals("NONE", EndCode.None.describe())
    }

    @Test
    fun aFrameKindOfAProtocolNamesItsPrefix() {
        assertEquals("FrameKind.None", FrameKind.None.toString())
        assertEquals("FrameKind(2)", FrameKind(2).toString())
        // 0x5753 is "WS": the line says which protocol, where the number alone sent a reader to the source.
        assertEquals("FrameKind(WS:2)", FrameKind(0x5753_0002).toString())
        assertEquals("FrameKind(0x1234:7)", FrameKind(0x1234_0007).toString())
        assertEquals("FrameKind(0x1:7)", FrameKind(0x0001_0007).toString())
    }
}
