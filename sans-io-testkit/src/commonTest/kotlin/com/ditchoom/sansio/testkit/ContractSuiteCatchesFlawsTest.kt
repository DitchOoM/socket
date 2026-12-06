package com.ditchoom.sansio.testkit

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.WriteBuffer
import com.ditchoom.buffer.managed
import com.ditchoom.sansio.ChainedBytes
import com.ditchoom.sansio.End
import com.ditchoom.sansio.Failure
import com.ditchoom.sansio.FailureKind
import com.ditchoom.sansio.Inlet
import com.ditchoom.sansio.Kept
import com.ditchoom.sansio.Machine
import com.ditchoom.sansio.Mark
import com.ditchoom.sansio.Nanos
import com.ditchoom.sansio.Next
import com.ditchoom.sansio.Outlet
import com.ditchoom.sansio.Put
import com.ditchoom.sansio.Want
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

/**
 * The suite is itself tested: each flaw below breaks one rule of an otherwise correct machine, and the suite must fail
 * with that rule, saying where. A suite that passed these would have stopped checking the rule.
 */
class ContractSuiteCatchesFlawsTest {
    /** The sample's suite, with the machine replaced by [flawed]. */
    private fun suite(
        failures: Failures = LengthPrefixedContractTest().failures,
        flawed: (EventLog) -> Machine,
    ): ContractSuite =
        object : ContractSuite() {
            private val good = LengthPrefixedContractTest()

            override fun machine(log: EventLog): Machine = flawed(log)

            override val transcript: ReadBuffer = good.transcript

            override val frameEnds: IntArray = good.frameEnds

            override val oversizedHeader: ReadBuffer = good.oversizedHeader

            override val failures: Failures = failures
        }

    private fun sample(log: EventLog): Machine = LengthPrefixedMachine(LIMIT, IDLE.inWholeNanoseconds, LoggedEvents(log))

    private fun assertBreaks(
        rule: ContractRule,
        check: () -> Unit,
    ) {
        val v = assertFailsWith<ContractViolation> { check() }
        assertEquals(rule, v.rule, v.message)
    }

    /** Reports every offer as an event: what it reports depends on how the bytes were split. */
    @Test
    fun anEventPerOfferBreaksReadForward() {
        val s =
            suite { log ->
                val inner = sample(log)
                object : Machine by inner {
                    override fun onBytes(
                        input: Inlet,
                        mark: Mark,
                        now: Nanos,
                    ): Want {
                        log.event("offered ${input.bytes.remaining()}")
                        return inner.onBytes(input, mark, now)
                    }
                }
            }
        assertBreaks(ContractRule.SplitChangedResult) { s.inboundIsReadForwardAtEverySplit() }
        assertBreaks(ContractRule.SplitChangedResult) { s.inboundIsReadForwardByteByByte() }
    }

    /** Hides the peer's finish from the machine, so a finish inside a frame is reported as an orderly end. */
    @Test
    fun anOrderlyEndInsideAFrameBreaksTheTypedEnd() {
        val s =
            suite { log ->
                val inner = sample(log)
                object : Machine by inner {
                    override fun onBytes(
                        input: Inlet,
                        mark: Mark,
                        now: Nanos,
                    ): Want = inner.onBytes(input, if (mark == Mark.Finished) Mark.None else mark, now)
                }
            }
        assertBreaks(ContractRule.UntypedEnd) { s.theStreamFinishingAtEveryOffsetGivesATypedEnd() }
    }

    /** Reads an oversized body instead of refusing it. */
    @Test
    fun readingAnOversizedFrameBreaksRefusalFromTheHeader() {
        val s = suite { log -> LengthPrefixedMachine(Int.MAX_VALUE, IDLE.inWholeNanoseconds, LoggedEvents(log)) }
        assertBreaks(ContractRule.NotRefusedFromHeader) { s.aFrameLargerThanTheLimitIsRefusedFromItsHeader() }
    }

    /** Never releases a kept piece. */
    @Test
    fun anUnreleasedPieceBreaksTheLeakGate() {
        val s =
            suite { log ->
                LengthPrefixedMachine(
                    LIMIT,
                    IDLE.inWholeNanoseconds,
                    object : LengthPrefixedEvents {
                        override fun piece(
                            kept: Kept,
                            mark: Mark,
                        ) = log.piece(kept.bytes, mark)

                        override fun ended(end: End<*>) = log.ended(end)
                    },
                )
            }
        assertBreaks(ContractRule.Leaked) { s.inboundIsReadForwardAtEverySplit() }
    }

    /** Writes its acks into scratch room when the link has none, and so loses them. */
    @Test
    fun droppingOutputWithoutRoomBreaksTheOnePath() {
        val s =
            suite { log ->
                val inner = sample(log)
                object : Machine by inner {
                    private val scratch = BufferFactory.managed().allocate(1024)
                    private val elsewhere =
                        object : Outlet {
                            override fun buffer(): WriteBuffer = scratch.also { it.resetForWrite() }

                            override fun cut(mark: Mark) {}

                            override fun link(
                                body: ChainedBytes,
                                mark: Mark,
                            ): Put = Put.Taken
                        }

                    override fun onFlush(
                        out: Outlet,
                        now: Nanos,
                    ): Next = inner.onFlush(if (out.buffer().remaining() == 0) elsewhere else out, now)
                }
            }
        assertBreaks(ContractRule.ZeroRoomChangedResult) { s.noRoomWritesNothingAndLosesNothing() }
    }

    /** A failure leaf that says both "try later" and "never": generic retry code would act on either. */
    private class BusyAndRefused :
        Failure.Unavailable,
        Failure.Rejected {
        override val kind: FailureKind get() = FailureKind.Busy
    }

    @Test
    fun aFailureInTwoGroupsIsCaught() {
        val s = suite(failures = Failures.of(BusyAndRefused())) { log -> sample(log) }
        assertBreaks(ContractRule.FailureNotInOneGroup) { s.everyFailureIsInExactlyOneGroup() }
    }

    /** A protocol's own failure whose kind id sits in sans-io's range without being one of sans-io's kinds. */
    private class SquattingKind : Failure.Rejected {
        override val kind: FailureKind get() = FailureKind(0x123)
    }

    /** The same leaf with the protocol's prefix in the upper half, as the id rule asks. */
    private class PrefixedKind : Failure.Rejected {
        override val kind: FailureKind get() = FailureKind(0x7_0001)
    }

    @Test
    fun aFailureKindInSansIosRangeThatIsNotSansIosIsCaught() {
        val s = suite(failures = Failures.of(SquattingKind())) { log -> sample(log) }
        assertBreaks(ContractRule.FailureKindUnowned) { s.everyFailureKindIsSansIosOrCarriesTheProtocolsPrefix() }
        suite(failures = Failures.of(PrefixedKind(), BusyNow())) { log -> sample(log) }
            .everyFailureKindIsSansIosOrCarriesTheProtocolsPrefix()
    }

    private class BusyNow : Failure.Unavailable {
        override val kind: FailureKind get() = FailureKind.Busy
    }

    /** Speaks first ("HI" on opening) and loses it when opened with no room: the opening is owed, not dropped. */
    @Test
    fun anOpeningDroppedForLackOfRoomIsCaught() {
        val s =
            suite { log ->
                object : Machine {
                    private val inner = SpeaksFirst(sample(log))
                    private var opened = false

                    override fun onBytes(
                        input: Inlet,
                        mark: Mark,
                        now: Nanos,
                    ): Want = inner.onBytes(input, mark, now)

                    override fun onFlush(
                        out: Outlet,
                        now: Nanos,
                    ): Next {
                        if (!opened) {
                            opened = true
                            if (out.buffer().remaining() < 2) return inner.onFlushAfterGreeting(out, now)
                        }
                        return inner.onFlush(out, now)
                    }

                    override fun onEnd(
                        end: End<*>,
                        now: Nanos,
                    ) = inner.onEnd(end, now)
                }
            }
        assertBreaks(ContractRule.ZeroRoomChangedResult) { s.theOpeningSurvivesNoRoom() }
    }

    @Test
    fun aMachineThatSpeaksFirstPassesTheWholeSuite() {
        val s = suite { log -> SpeaksFirst(sample(log)) }
        s.theOpeningSurvivesNoRoom()
        s.noRoomWritesNothingAndLosesNothing()
        s.outputIsTheSameWhateverTheRoom()
        s.inboundIsReadForwardAtEverySplit()
        s.theStreamFinishingAtEveryOffsetGivesATypedEnd()
        s.theLinkLostAtEveryOffsetEndsOnceAsLost()
    }

    /**
     * The sample with a greeting: "HI" owed from the opening, written once there is room, before anything else. Its
     * peer would answer only after reading it, so the suite's transcript is fed after the opening went out.
     */
    private class SpeaksFirst(
        private val inner: Machine,
    ) : Machine {
        private var greeted = false

        fun onFlushAfterGreeting(
            out: Outlet,
            now: Nanos,
        ): Next {
            greeted = true
            return inner.onFlush(out, now)
        }

        override fun onBytes(
            input: Inlet,
            mark: Mark,
            now: Nanos,
        ): Want = inner.onBytes(input, mark, now)

        override fun onFlush(
            out: Outlet,
            now: Nanos,
        ): Next {
            if (!greeted) {
                val b = out.buffer()
                if (b.remaining() < 2) return Next.Idle
                b.writeByte('H'.code.toByte())
                b.writeByte('I'.code.toByte())
                greeted = true
            }
            return inner.onFlush(out, now)
        }

        override fun onEnd(
            end: End<*>,
            now: Nanos,
        ) = inner.onEnd(end, now)
    }

    /** Answers `Want.atLeast(1)` while a byte sits unread: the host would offer it forever. */
    @Test
    fun askingForWhatIsAlreadyThereIsASpin() {
        val h =
            MachineHarness(
                object : Machine {
                    override fun onBytes(
                        input: Inlet,
                        mark: Mark,
                        now: Nanos,
                    ): Want = Want.atLeast(1)

                    override fun onFlush(
                        out: Outlet,
                        now: Nanos,
                    ): Next = Next.Idle

                    override fun onEnd(
                        end: End<*>,
                        now: Nanos,
                    ) {}
                },
            )
        assertBreaks(ContractRule.Spin) { h.feed("x") }
    }
}
