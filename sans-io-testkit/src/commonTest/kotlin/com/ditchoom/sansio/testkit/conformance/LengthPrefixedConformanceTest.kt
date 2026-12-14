package com.ditchoom.sansio.testkit.conformance

import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.outcome.End
import com.ditchoom.sansio.testkit.EventLog
import com.ditchoom.sansio.testkit.IDLE
import com.ditchoom.sansio.testkit.LIMIT
import com.ditchoom.sansio.testkit.LengthPrefixedMachine
import com.ditchoom.sansio.testkit.LoggedEvents
import com.ditchoom.sansio.testkit.MachineHarness
import com.ditchoom.sansio.testkit.frames
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/** What the sample machine's link ends as: the typed place of the end, or still open. */
sealed interface Ended {
    data object Open : Ended

    data class As(
        val end: String,
    ) : Ended
}

/** The kit's sample table (L0): the length-prefixed machine, one row per rule, each at every split. */
class LengthPrefixedConformanceTest : ConformanceTable<Ended>("length-prefixed") {
    override val workBudget get() = WorkBudget(base = 16, perByte = 8)

    private fun row(
        rule: String,
        bytes: ReadBuffer,
        verdict: Ended,
        finish: Boolean = false,
    ) = Case(
        CaseId.Rfc(0, "sample", rule),
        script {
            peer(bytes)
            if (finish) peerFinishes()
        },
        verdict,
    )

    override val cases: List<Case<Ended>> =
        listOf(
            row("whole frames then an orderly finish", frames(3, 0, 1), Ended.As("PeerFinished"), finish = true),
            row("a frame within the limit leaves the link open", frames(LIMIT), Ended.Open),
            row("a frame past the limit is refused from its header", frames(LIMIT + 1), Ended.As("WeReset")),
            row("finishing inside a frame is a truncation", frames(7).also { it.setLimit(5) }, Ended.As("Truncated"), finish = true),
        )

    override fun observe(
        case: Case<Ended>,
        steps: List<Step>,
    ): Ended {
        val log = EventLog()
        val h = MachineHarness(LengthPrefixedMachine(LIMIT, IDLE.inWholeNanoseconds, LoggedEvents(log)))
        h.room(Int.MAX_VALUE)
        for (step in steps) {
            when (step) {
                is Step.Peer -> if (!h.isEnded) h.feed(step.bytes)
                is Step.Advance -> h.advance(step.by.inWholeNanoseconds)
                Step.PeerFinishes -> if (!h.isEnded) h.finish()
                Step.LinkLost -> if (!h.isEnded) h.lose()
            }
        }
        if (!h.isEnded) return Ended.Open
        return Ended.As(
            when (log.lastEnd) {
                End.PeerFinished -> "PeerFinished"
                is End.WeReset -> "WeReset"
                is End.Truncated -> "Truncated"
                else -> log.lastEnd.toString()
            },
        )
    }
}

private val lengthPrefixed = LengthPrefixedConformanceTest()

private val sampleExternal = listOf(CaseId.Autobahn(1, 1, 1), CaseId.Autobahn(1, 1, 2), CaseId.H3Spec("a rule"))

private fun sampleLedger() =
    ledger("sample", sampleExternal) {
        inProcess(
            "length-prefixed",
            CaseId.Autobahn(1, 1, 1),
            row = CaseId.Rfc(0, "sample", "a frame past the limit is refused from its header"),
        )
        externalOnly(CaseId.Autobahn(1, 1, 2), ExternalReason.Performance)
        notApplicable(CaseId.H3Spec("a rule"), NaReason.RoleNotPlayed)
    }

/** The kit tests itself: a failing row, a replay, and the ledger's three failures are each caught. */
class ConformanceKitTest {
    @Test
    fun aWrongVerdictIsReportedWithItsReplayLine() {
        val wrong =
            object : ConformanceTable<Ended>("wrong") {
                override val cases = listOf(Case(CaseId.Autobahn(6, 4, 3), script { peer(frames(1)) }, Ended.As("WeReset")))

                override fun observe(
                    case: Case<Ended>,
                    steps: List<Step>,
                ) = Ended.Open
            }
        val failure = assertFailsWith<AssertionError> { wrong.everyCaseHoldsAtEverySplit() }
        val text = failure.message.orEmpty()
        assertTrue("CaseId.Autobahn(6, 4, 3)" in text, text)
        assertTrue("Replay(CaseId.Autobahn(6, 4, 3), Split.At(1), seed = 0," in text, text)
        assertFailsWith<AssertionError> { wrong.replay(CaseId.Autobahn(6, 4, 3), Split.At(1)) }
    }

    @Test
    fun theSampleLedgerIsComplete() {
        sampleLedger().check(listOf(lengthPrefixed))
    }

    @Test
    fun aMissingIdAnExtraIdAndARemovedRowEachFailTheLedger() {
        val missing =
            ledger("sample", sampleExternal) {
                inProcess(
                    "length-prefixed",
                    CaseId.Autobahn(1, 1, 1),
                    CaseId.Rfc(0, "sample", "a frame past the limit is refused from its header"),
                )
            }
        assertTrue("missing" in assertFailsWith<AssertionError> { missing.check(listOf(lengthPrefixed)) }.message.orEmpty())
        val extra = ledger("sample", emptyList()) { externalOnly(CaseId.Autobahn(9, 9, 9), ExternalReason.RealPeer) }
        assertTrue("extra" in assertFailsWith<AssertionError> { extra.check(listOf(lengthPrefixed)) }.message.orEmpty())
        val removed = ledger("sample", emptyList()) { inProcess("length-prefixed", CaseId.Rfc(0, "sample", "a row nobody wrote")) }
        assertTrue("removed or renamed" in assertFailsWith<AssertionError> { removed.check(listOf(lengthPrefixed)) }.message.orEmpty())
        assertEquals(3, sampleExternal.size)
    }

    @Test
    fun aDeviationHoldsTheRowsPinnedVerdictAndNamesWhatTheRuleRequires() {
        val row = lengthPrefixed.cases.first()
        val pinned = row.verdict.toString()
        val holds =
            ledger(
                "sample",
                emptyList(),
            ) { deviates("length-prefixed", row.id, Deviation("RFC 0 §0", required = "something else", observed = pinned)) }
        holds.check(listOf(lengthPrefixed))
        val drifted =
            ledger("sample", emptyList()) { deviates("length-prefixed", row.id, Deviation("RFC 0 §0", required = "x", observed = "y")) }
        assertTrue("the row pins" in assertFailsWith<AssertionError> { drifted.check(listOf(lengthPrefixed)) }.message.orEmpty())
        assertFailsWith<IllegalArgumentException> { Deviation("RFC 0 §0", required = pinned, observed = pinned) }
        assertTrue("1 in existing tests" in ledger("sample", emptyList()) { inTests(CaseId.Rfc(0, "s", "r"), "A#a", "B#b") }.summary())
    }

    @Test
    fun aSplitCutsEveryPeerStepAndNoByteIsLost() {
        val s = script { peer(frames(3, 1)) }
        assertEquals(8, s.longestPeerStep)
        for (split in s.splits()) assertEquals(8, s.played(split).sumOf { (it as Step.Peer).bytes.remaining() }, split.source)
        assertEquals(2, s.played(Split.At(4)).size)
        assertEquals(8, s.played(Split.ByteByByte).size)
    }
}
