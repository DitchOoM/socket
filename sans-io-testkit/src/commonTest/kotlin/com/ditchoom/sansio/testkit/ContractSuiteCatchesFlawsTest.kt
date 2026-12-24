@file:OptIn(com.ditchoom.buffer.InternalBufferApi::class)

package com.ditchoom.sansio.testkit

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.WriteBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.managed
import com.ditchoom.buffer.pool.ByteSegments
import com.ditchoom.buffer.pool.forEachRunInPlace
import com.ditchoom.outcome.Busy
import com.ditchoom.outcome.BusyKind
import com.ditchoom.outcome.End
import com.ditchoom.outcome.Failure
import com.ditchoom.outcome.Feature
import com.ditchoom.outcome.FrameKind
import com.ditchoom.outcome.Limit
import com.ditchoom.outcome.LimitExceeded
import com.ditchoom.outcome.LossKind
import com.ditchoom.outcome.NotNegotiated
import com.ditchoom.outcome.Rejected
import com.ditchoom.outcome.Unavailable
import com.ditchoom.sansio.Inlet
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
                        // Reads the kept bytes and never closes them: the planted leak.
                        override fun piece(
                            kept: ByteSegments,
                            mark: Mark,
                        ) {
                            kept.forEachRunInPlace { log.piece(it, Mark.None) }
                            log.piece(ReadBuffer.EMPTY_BUFFER, mark)
                        }

                        override fun ended(end: Failure) = log.ended(end)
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
                    private val scratch = BufferFactory.managed().allocate(1024.bytes)
                    private val elsewhere =
                        object : Outlet {
                            override fun buffer(): WriteBuffer = scratch.also { it.resetForWrite() }

                            override fun cut(mark: Mark) {}

                            override fun link(
                                body: ByteSegments,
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
        Unavailable,
        Rejected

    @Test
    fun aFailureInTwoGroupsIsCaught() {
        val s = suite(failures = Failures.of(BusyAndRefused())) { log -> sample(log) }
        assertBreaks(ContractRule.FailureNotInOneGroup) { s.everyFailureIsInExactlyOneGroup() }
    }

    @Test
    fun aFailureKindInOutcomesRangeThatIsNotOutcomesIsCaught() {
        val squatting =
            listOf(
                Busy(BusyKind(0x123)),
                LimitExceeded(Limit(0x123), 2, 1),
                NotNegotiated(Feature(0x123)),
                End.Lost(LossKind(0x123)),
                End.Overrun(Limit(0x123), 1),
                End.Truncated(FrameKind(0x123), 2, 1),
            )
        for (f in squatting) {
            val s = suite(failures = Failures.of(f)) { log -> sample(log) }
            assertBreaks(ContractRule.FailureKindUnowned) { s.everyFailureKindIsOutcomesOrCarriesTheProtocolsPrefix() }
        }
        suite(failures = Failures.of(Busy(BusyKind(0x7_0001)), Busy(BusyKind.Queue), End.Lost(LossKind.Other))) { log -> sample(log) }
            .everyFailureKindIsOutcomesOrCarriesTheProtocolsPrefix()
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
                        end: Failure,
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
            end: Failure,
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
                    ): Want = Want.atLeast(1.bytes)

                    override fun onFlush(
                        out: Outlet,
                        now: Nanos,
                    ): Next = Next.Idle

                    override fun onEnd(
                        end: Failure,
                        now: Nanos,
                    ) {}
                },
            )
        assertBreaks(ContractRule.Spin) { h.feed("x") }
    }

    /** Reads one frame per offer and answers `Want.More`: a second whole frame in the same delivery waits for new bytes. */
    @Test
    fun oneFramePerOfferIsAStall() {
        val s =
            suite { log ->
                val inner = sample(log)
                object : Machine by inner {
                    override fun onBytes(
                        input: Inlet,
                        mark: Mark,
                        now: Nanos,
                    ): Want {
                        val b = input.bytes
                        val limit = b.limit()
                        val at = b.position()
                        if (limit - at < LengthPrefixed.HEADER_BYTES) return inner.onBytes(input, mark, now)
                        val frameEnd = at + LengthPrefixed.HEADER_BYTES + (b.getShort(at).toInt() and 0xffff)
                        if (frameEnd >= limit) return inner.onBytes(input, mark, now)
                        b.setLimit(frameEnd)
                        val want = inner.onBytes(input, Mark.None, now)
                        b.setLimit(limit)
                        return want.fold({ Want.More }, { Want.More }, { want }, { want })
                    }
                }
            }
        assertBreaks(ContractRule.Stalled) { s.nothingReadableWaitsForNewBytes() }
    }

    @Test
    fun theSampleLeavesNothingReadableWaiting() {
        suite { log -> sample(log) }.nothingReadableWaitsForNewBytes()
        suite { log -> SpeaksFirst(sample(log)) }.nothingReadableWaitsForNewBytes()
    }

    /** Answers `Next.Reoffer` at every flush and reads nothing: the host would offer and flush forever. */
    @Test
    fun aReofferThatReadsNothingAskedAgainIsASpin() {
        assertBreaks(ContractRule.Spin) { MachineHarness(Reoffers(reads = 0, from = 0, until = Int.MAX_VALUE)).room(1) }
    }

    /** Reads a byte per offer and answers `Next.Reoffer` until it has three: each re-offer is progress. */
    @Test
    fun aChainOfReoffersThatEachReadIsProgress() {
        val m = Reoffers(reads = 1, from = 1, until = 3)
        val h = MachineHarness(m)
        h.feed("abcd")
        assertEquals("abc", m.seen.toString())
        h.feed("e")
        assertEquals("abcd", m.seen.toString(), "after the chain, one byte per new delivery again")
    }

    /** Reads up to [reads] bytes per offer, answers `Want.More`, and `Next.Reoffer` while it has seen [from] until [until]. */
    private class Reoffers(
        private val reads: Int,
        private val from: Int,
        private val until: Int,
    ) : Machine {
        val seen = StringBuilder()

        override fun onBytes(
            input: Inlet,
            mark: Mark,
            now: Nanos,
        ): Want {
            val b = input.bytes
            repeat(minOf(reads, b.remaining())) { seen.append(b.readByte().toInt().toChar()) }
            return Want.More
        }

        override fun onFlush(
            out: Outlet,
            now: Nanos,
        ): Next = if (seen.length in from until until) Next.Reoffer else Next.Idle

        override fun onEnd(
            end: Failure,
            now: Nanos,
        ) {}
    }
}
