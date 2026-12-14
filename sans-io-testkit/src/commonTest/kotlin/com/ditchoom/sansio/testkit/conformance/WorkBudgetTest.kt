package com.ditchoom.sansio.testkit.conformance

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.managed
import com.ditchoom.outcome.Failure
import com.ditchoom.sansio.Inlet
import com.ditchoom.sansio.Machine
import com.ditchoom.sansio.Mark
import com.ditchoom.sansio.Nanos
import com.ditchoom.sansio.Next
import com.ditchoom.sansio.Outlet
import com.ditchoom.sansio.Want
import com.ditchoom.sansio.testkit.MachineHarness
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

private const val NEWLINE: Byte = 10

/** A line of [length] bytes, ended by a newline. */
private fun line(length: Int): ReadBuffer {
    val b = BufferFactory.managed().allocate((length + 1).bytes)
    repeat(length) { b.writeByte('a'.code.toByte()) }
    b.writeByte(NEWLINE)
    b.resetForRead()
    return b
}

/** Reads each byte as it arrives and remembers whether the newline came: work grows with the bytes, once each. */
private class ReadsEachByteOnce : Machine {
    var found = false

    override fun onBytes(
        input: Inlet,
        mark: Mark,
        now: Nanos,
    ): Want {
        val bytes = input.bytes
        while (bytes.hasRemaining()) if (bytes.readByte() == NEWLINE) found = true
        return Want.More
    }

    override fun onFlush(
        out: Outlet,
        now: Nanos,
    ): Next = Next.Idle

    override fun onEnd(
        end: Failure,
        now: Nanos,
    ) = Unit
}

/** Looks for the newline from the first unread byte on every arrival and reads nothing until it is there: O(n^2) for a line sent a byte at a time. */
private class RescansTheWholeLine : Machine {
    var found = false

    override fun onBytes(
        input: Inlet,
        mark: Mark,
        now: Nanos,
    ): Want {
        val bytes = input.bytes
        val from = bytes.position()
        for (i in from until bytes.limit()) {
            if (bytes.get(i) == NEWLINE) {
                found = true
                bytes.position(bytes.limit())
                break
            }
        }
        return Want.More
    }

    override fun onFlush(
        out: Outlet,
        now: Nanos,
    ): Next = Next.Idle

    override fun onEnd(
        end: Failure,
        now: Nanos,
    ) = Unit
}

/** Leaves the line unread until its newline is there, but remembers how far it looked: each arrival looks only at what is new. */
private class ResumesItsScan : Machine {
    var found = false
    private var looked = 0

    override fun onBytes(
        input: Inlet,
        mark: Mark,
        now: Nanos,
    ): Want {
        val bytes = input.bytes
        val from = bytes.position()
        for (i in from + looked until bytes.limit()) {
            looked++
            if (bytes.get(i) == NEWLINE) {
                found = true
                bytes.position(bytes.limit())
                break
            }
        }
        return Want.More
    }

    override fun onFlush(
        out: Outlet,
        now: Nanos,
    ): Next = Next.Idle

    override fun onEnd(
        end: Failure,
        now: Nanos,
    ) = Unit
}

private fun lineTable(
    name: String,
    machine: () -> Pair<Machine, () -> Boolean>,
    lineLength: Int,
    metering: Metering = Metering.Shown,
): ConformanceTable<Boolean> =
    object : ConformanceTable<Boolean>(name) {
        override val cases: List<Case<Boolean>> =
            listOf(Case(CaseId.Rfc(0, "work", "a line of $lineLength bytes ends at its newline"), script { peer(line(lineLength)) }, true))

        // 16 to open, 8 a byte: a machine that reads each byte a few times fits, one that reads the line again per byte does not.
        override val workBudget get() = WorkBudget(base = 16, perByte = 8)

        override fun observe(
            case: Case<Boolean>,
            steps: List<Step>,
        ): Boolean {
            val (m, found) = machine()
            val h = MachineHarness(m)
            h.metering = metering
            h.room(Int.MAX_VALUE)
            for (step in steps) if (step is Step.Peer) h.feed(step.bytes)
            return found()
        }
    }

/** The work budget catches a per-split cost blowup, on every platform alike, and lets linear work through. */
class WorkBudgetTest {
    private fun linear(length: Int) =
        lineTable("linear", {
            val m = ReadsEachByteOnce()
            m to { m.found }
        }, length)

    private fun quadratic(length: Int) =
        lineTable("quadratic", {
            val m = RescansTheWholeLine()
            m to { m.found }
        }, length)

    @Test
    fun aMachineThatReadsEachByteOnceHoldsItsBudgetAtEverySplit() {
        linear(300).everyCaseHoldsAtEverySplit()
    }

    @Test
    fun aMachineThatRescansTheLineOnEveryArrivalFailsItAtTheSplitThatCutsItFinest() {
        val failure = assertFailsWith<AssertionError> { quadratic(300).everyCaseHoldsAtEverySplit() }
        val text = failure.message.orEmpty()
        assertTrue("over its budget of ${16 + 8 * 301} units" in text, text)
        assertTrue("Split.ByteByByte" in text, text)
        assertTrue("offered bytes" in text, text)
        assertTrue("Replay(CaseId.Rfc(0, \"work\"" in text, text)
    }

    private fun resuming(
        length: Int,
        metering: Metering,
    ) = lineTable("resuming", {
        val m = ResumesItsScan()
        m to { m.found }
    }, length, metering)

    @Test
    fun aMachineThatResumesItsScanIsChargedForEveryByteShownAgainWhenMeteredByWhatIsShown() {
        assertFailsWith<AssertionError> { resuming(300, Metering.Shown).everyCaseHoldsAtEverySplit() }
    }

    @Test
    fun aMachineThatResumesItsScanIsChargedForWhatItLookedAtWhenMeteredByWhatItExamined() {
        resuming(300, Metering.Examined).everyCaseHoldsAtEverySplit()
        resuming(3000, Metering.Examined).everyCaseHoldsAtEverySplit()
    }

    @Test
    fun aMachineThatRescansTheLineFailsWhenMeteredByWhatItExaminedToo() {
        val failure =
            assertFailsWith<AssertionError> {
                lineTable("quadratic-examined", {
                    val m = RescansTheWholeLine()
                    m to { m.found }
                }, 300, Metering.Examined).everyCaseHoldsAtEverySplit()
            }
        assertTrue("examined bytes" in failure.message.orEmpty(), failure.message.orEmpty())
    }

    @Test
    fun theSameMachineWholeIsLinearSoOnlyTheCutsFailIt() {
        // One piece: the rescan is one pass. The failure is the split's, not the case's.
        quadratic(300).replay(
            CaseId.Rfc(0, "work", "a line of 300 bytes ends at its newline"),
            Split.Whole,
        )
        assertFailsWith<AssertionError> {
            quadratic(300).replay(
                CaseId.Rfc(0, "work", "a line of 300 bytes ends at its newline"),
                Split.ByteByByte,
            )
        }
    }

    @Test
    fun theWorkOfARunIsTheSameEveryTimeItRuns() {
        val counted = ArrayList<Long>()
        repeat(2) {
            val table =
                object : ConformanceTable<Boolean>("count") {
                    override val cases = listOf(Case(CaseId.Rfc(0, "work", "count"), script { peer(line(50)) }, true))

                    // The machine is the quadratic one: this test counts its work, it does not hold it to a budget.
                    override val workBudget get() = WorkBudget(base = 1_000_000, perByte = 0)

                    override fun observe(
                        case: Case<Boolean>,
                        steps: List<Step>,
                    ): Boolean {
                        val m = RescansTheWholeLine()
                        val h = MachineHarness(m)
                        h.room(Int.MAX_VALUE)
                        for (step in steps) if (step is Step.Peer) h.feed(step.bytes)
                        counted += WorkMeter.offeredBytesSoFar()
                        return m.found
                    }
                }
            table.replay(CaseId.Rfc(0, "work", "count"), Split.ByteByByte)
        }
        assertEquals(counted[0], counted[1])
        // 51 arrivals showed the machine 1 + 2 + ... + 51 bytes.
        assertEquals(51L * 52 / 2, counted[0])
    }

    @Test
    fun aBudgetIsBaseAndPerByteAndSquaredPermille() {
        assertEquals(16L + 8 * 100, WorkBudget(16, 8).allowed(100))
        assertEquals(16L + 8 * 100 + 500L * 100 * 100 / 1000, WorkBudget(16, 8, 500).allowed(100))
    }
}
