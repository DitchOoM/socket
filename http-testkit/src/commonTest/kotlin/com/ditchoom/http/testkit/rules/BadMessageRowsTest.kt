package com.ditchoom.http.testkit.rules

import com.ditchoom.http.BadMessage
import com.ditchoom.outcome.End
import com.ditchoom.outcome.Evidence
import com.ditchoom.outcome.FrameKind
import com.ditchoom.outcome.RawCode
import com.ditchoom.outcome.SpecRef
import com.ditchoom.outcome.WireCode
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/** The table holds itself: a rule of the wrong kind, and a mistake that went through, each fail exactly their row. */
class BadMessageRowsTest {
    private class Plain(
        override val path: String,
    ) : End.Violated {
        override val code: WireCode get() = RawCode(1)
        override val spec: SpecRef get() = SpecRef("RFC 9112 section 2.2")
        override val at: FrameKind get() = FrameKind.None
        override val evidence: Evidence get() = Evidence.None
    }

    private class AHost(
        base: End.Violated = Plain("Planted/Host"),
    ) : BadMessage.Host,
        End.Violated by base

    private class AHeader(
        base: End.Violated = Plain("Planted/Header"),
    ) : BadMessage.Header,
        End.Violated by base

    private class ALength(
        base: End.Violated = Plain("Planted/Length"),
    ) : BadMessage.Length,
        End.Violated by base

    private class AStatus(
        base: End.Violated = Plain("Planted/Status"),
    ) : BadMessage.Status,
        End.Violated by base

    private fun planted(kind: BadKind): End.Violated =
        when (kind) {
            BadKind.Host -> AHost()
            BadKind.Header -> AHeader()
            BadKind.Length -> ALength()
            BadKind.Status -> AStatus()
        }

    @Test
    fun aVersionThatAgreesWithEveryRowHasNoFailure() {
        for (wire in Wire.entries) {
            assertEquals(emptyList(), BadMessageRows.failures(wire) { planted(it.kind) }, "$wire")
        }
    }

    @Test
    fun aRuleOfTheWrongKindFailsExactlyItsRow() {
        val failures = BadMessageRows.failures(Wire.Http2) { if (it.id == "contentLengthNotANumber") AHeader() else planted(it.kind) }
        assertEquals(1, failures.size, failures.toString())
        assertTrue(failures.single().startsWith("contentLengthNotANumber") && "Header" in failures.single(), failures.toString())
    }

    @Test
    fun aMistakeThatWentThroughFailsItsRow() {
        val failures = BadMessageRows.failures(Wire.Http3) { null }
        assertEquals(BadMessageRows.rows.count { Wire.Http3 in it.wires }, failures.size, failures.toString())
    }

    @Test
    fun aRuleThatIsNoSharedKindHasNone() {
        assertEquals(emptyList(), kindsOf(Plain("x")))
    }

    private class Both(
        base: End.Violated = Plain("Planted/Both"),
    ) : BadMessage.Header,
        BadMessage.Length,
        End.Violated by base

    @Test
    fun aRuleThatIsTwoKindsFailsItsRow() {
        val failures = BadMessageRows.failures(Wire.Http2) { Both() }
        assertEquals(BadMessageRows.rows.count { Wire.Http2 in it.wires }, failures.size, failures.toString())
    }

    @Test
    fun theSpecificationListKnowsASectionAndRefusesOneThatIsNot() {
        assertEquals(emptyList(), RfcSections.problems("RFC 9114 section 7.2.4.1"))
        assertEquals(1, RfcSections.problems("RFC 9114 section 7.2.4.9").size)
        assertEquals(1, RfcSections.problems("RFC 1 section 1").size)
        assertEquals(1, RfcSections.problems("section 8.1").size)
    }

    @Test
    fun atLeastOneRowRunsInAllThreeVersions() {
        assertNotNull(BadMessageRows.rows.firstOrNull { it.wires.size == 3 })
    }

    @Test
    fun aRowAVersionCannotMeetSaysWhyAndEveryRowRunsInAVersion() {
        for (row in BadMessageRows.rows) {
            assertTrue(row.wires.isNotEmpty(), "${row.id}: a row that no version runs says nothing")
            for ((wire, why) in row.cannotHappen) assertTrue(why.length > 20, "${row.id} ($wire): the reason")
            assertEquals(Wire.entries.toSet(), row.wires + row.cannotHappen.keys, row.id)
        }
        assertEquals(
            BadMessageRows.rows.size,
            BadMessageRows.rows
                .map { it.id }
                .toSet()
                .size,
        )
    }

    @Test
    fun everyKindHasARowAndTheHostMistakesAreThere() {
        for (kind in BadKind.entries) assertTrue(BadMessageRows.rows.any { it.kind == kind }, "$kind")
        val hostRows =
            listOf(
                "hostMissing",
                "hostInvalid",
                "hostTwice",
                "hostDiffersFromAuthority",
                "authorityInvalid",
                "hostEmpty",
                "hostBlank",
                "hostPortOnly",
                "authorityEmpty",
                "authorityPortOnly",
                "optionsStarEmptyHost",
            )
        for (id in hostRows) {
            assertEquals(BadKind.Host, BadMessageRows.rows.single { it.id == id }.kind, id)
        }
    }
}
