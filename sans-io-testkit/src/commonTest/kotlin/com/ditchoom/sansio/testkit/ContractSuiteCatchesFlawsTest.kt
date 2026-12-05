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
import com.ditchoom.sansio.NeverThis
import com.ditchoom.sansio.Next
import com.ditchoom.sansio.NotNow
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
        failures: List<Failure> = LengthPrefixedContractTest().failures,
        flawed: (EventLog) -> Machine,
    ): ContractSuite =
        object : ContractSuite() {
            private val good = LengthPrefixedContractTest()

            override fun machine(log: EventLog): Machine = flawed(log)

            override val transcript: ReadBuffer = good.transcript

            override val frameEnds: IntArray = good.frameEnds

            override val oversizedHeader: ReadBuffer = good.oversizedHeader

            override val failures: List<Failure> = failures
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
        NotNow,
        NeverThis {
        override val kind: FailureKind get() = FailureKind.Busy
    }

    @Test
    fun aFailureInTwoGroupsIsCaught() {
        val s = suite(failures = listOf(BusyAndRefused())) { log -> sample(log) }
        assertBreaks(ContractRule.FailureNotInOneGroup) { s.everyFailureIsInExactlyOneGroup() }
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
