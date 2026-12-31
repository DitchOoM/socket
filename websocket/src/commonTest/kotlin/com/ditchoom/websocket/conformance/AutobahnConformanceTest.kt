package com.ditchoom.websocket.conformance

import com.ditchoom.sansio.testkit.conformance.Case
import com.ditchoom.sansio.testkit.conformance.ConformanceTable
import com.ditchoom.sansio.testkit.conformance.LedgerSuite
import com.ditchoom.sansio.testkit.conformance.Split
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/*
 * Autobahn|Testsuite over the WebSocket carrier, in process. Every section is a kit `ConformanceTable`: each row (the
 * testsuite's own frames and expectations) runs against a fresh `WsCarrier` at every split of its wire, judged by
 * Autobahn's own criteria. A failing row prints its `Replay(...)` line; every failing row of a section is reported at once.
 */
internal class Autobahn1Test : AutobahnTable("autobahn-1", sectionRows(1))

internal class Autobahn2Test : AutobahnTable("autobahn-2", sectionRows(2))

internal class Autobahn3Test : AutobahnTable("autobahn-3", sectionRows(3))

internal class Autobahn4Test : AutobahnTable("autobahn-4", sectionRows(4))

internal class Autobahn5Test : AutobahnTable("autobahn-5", sectionRows(5))

internal class Autobahn6Test : AutobahnTable("autobahn-6", sectionRows(6))

internal class Autobahn7Test : AutobahnTable("autobahn-7", sectionRows(7))

internal class Autobahn9WholeTest : AutobahnTable("autobahn-9-whole", sectionRows(9).filter { it.id.parts[1] in listOf(1, 2) })

internal class Autobahn9FragmentsTest : AutobahnTable("autobahn-9-fragments", sectionRows(9).filter { it.id.parts[1] in listOf(3, 4) })

internal class Autobahn9WritesTest : AutobahnTable("autobahn-9-writes", sectionRows(9).filter { it.id.parts[1] in listOf(5, 6) })

internal class Autobahn9RoundTripsTest : AutobahnTable("autobahn-9-roundtrips", sectionRows(9).filter { it.id.parts[1] in listOf(7, 8) })

internal class Autobahn10Test : AutobahnTable("autobahn-10", sectionRows(10))

internal class Autobahn1FramedTest : AutobahnTable("autobahn-1", sectionRows(1), framed = true)

internal class Autobahn2FramedTest : AutobahnTable("autobahn-2", sectionRows(2), framed = true)

internal class Autobahn3FramedTest : AutobahnTable("autobahn-3", sectionRows(3), framed = true)

internal class Autobahn4FramedTest : AutobahnTable("autobahn-4", sectionRows(4), framed = true)

internal class Autobahn5FramedTest : AutobahnTable("autobahn-5", sectionRows(5), framed = true)

internal class Autobahn6FramedTest : AutobahnTable("autobahn-6", sectionRows(6), framed = true)

internal class Autobahn7FramedTest : AutobahnTable("autobahn-7", sectionRows(7), framed = true)

internal class Autobahn10FramedTest : AutobahnTable("autobahn-10", sectionRows(10), framed = true)

internal class Autobahn12Part1Test : AutobahnTable("autobahn-12.1", sectionRows(12).filter { it.id.parts[1] == 1 })

internal class Autobahn12Part2Test : AutobahnTable("autobahn-12.2", sectionRows(12).filter { it.id.parts[1] == 2 })

internal class Autobahn12Part3Test : AutobahnTable("autobahn-12.3", sectionRows(12).filter { it.id.parts[1] == 3 })

internal class Autobahn12Part4Test : AutobahnTable("autobahn-12.4", sectionRows(12).filter { it.id.parts[1] == 4 })

internal class Autobahn12Part5Test : AutobahnTable("autobahn-12.5", sectionRows(12).filter { it.id.parts[1] == 5 })

internal class Autobahn13Part1Test : AutobahnTable("autobahn-13.1", sectionRows(13).filter { it.id.parts[1] == 1 })

internal class Autobahn13Part2Test : AutobahnTable("autobahn-13.2", sectionRows(13).filter { it.id.parts[1] == 2 })

internal class Autobahn13Part3Test : AutobahnTable("autobahn-13.3", sectionRows(13).filter { it.id.parts[1] == 3 })

internal class Autobahn13Part4Test : AutobahnTable("autobahn-13.4", sectionRows(13).filter { it.id.parts[1] == 4 })

internal class Autobahn13Part5Test : AutobahnTable("autobahn-13.5", sectionRows(13).filter { it.id.parts[1] == 5 })

internal class Autobahn13Part6Test : AutobahnTable("autobahn-13.6", sectionRows(13).filter { it.id.parts[1] == 6 })

internal class Autobahn13Part7Test : AutobahnTable("autobahn-13.7", sectionRows(13).filter { it.id.parts[1] == 7 })

/** The kit's coverage check: the pinned case list is accounted for exactly, and every in-process entry names a live row. */
internal class AutobahnLedgerTest : LedgerSuite() {
    override val ledger get() = autobahnLedger
    override val tables: List<ConformanceTable<*>> get() = autobahnTables

    @Test
    fun thePinnedListIsAsLongAsAutobahnsAndAgreesWithItsCaseNumbers() {
        assertEquals(autobahnPinned.size, autobahnPinned.toSet().size, "a case listed twice")
        for ((text, number) in autobahnAnchors) {
            assertEquals(number, autobahnPinned.indexOf(AutobahnId.of(text)) + 1, "case number of $text")
        }
        assertEquals(allRows.size, allRows.map { it.id }.toSet().size, "a row written twice")
        assertEquals(autobahnPinned.size, allRows.size, "a pinned case without a row")
        val unknown = allRows.map { it.id }.filter { it !in autobahnPinned }
        assertTrue(unknown.isEmpty(), "rows for cases the testsuite does not have: ${unknown.map { it.text }}")
    }

    /** The judge can go red: a wrong echo, a wrong close code and a client that does not fail the connection each fail. */
    @Test
    fun aRowThatIsWrongGoesRed() {
        fun verdict(row: AutobahnRow): Verdict {
            val table = tableOf("wrong", listOf(row))
            val case: Case<Verdict> = table.cases.single()
            return table.observe(case, case.script.played(Split.Whole))
        }
        val real = autobahnRows.first { it.id == AutobahnId.of("1.1.2") }
        assertEquals(Verdict.Passes, verdict(real))
        val shortEcho =
            AutobahnRow(
                real.id,
                real.what,
                real.steps,
                real.tail,
                real.autoClose,
                Expect(listOf(Ev.Msg(false, Bytes(ByteArray(124) { '*'.code.toByte() }))), emptyList(), real.expect.close),
            )
        assertTrue(verdict(shortEcho) is Verdict.Fails)
        val wrongCode = autobahnRows.first { it.id == AutobahnId.of("3.1") }
        val other =
            AutobahnRow(
                wrongCode.id,
                wrongCode.what,
                wrongCode.steps,
                wrongCode.tail,
                wrongCode.autoClose,
                Expect(emptyList(), emptyList(), CloseExpect.Required(false, listOf(1007), false)),
            )
        assertTrue(verdict(other) is Verdict.Fails)
        // a big message is judged by its hash: one byte of it different is a different echo
        val big = allRows.first { it.id == AutobahnId.of("9.1.1") }
        assertEquals(Verdict.Passes, verdict(big))
        val digest = big.expect.ok.single() as Ev.Digest
        val flipped =
            AutobahnRow(
                big.id,
                big.what,
                big.steps,
                big.tail,
                big.autoClose,
                Expect(listOf(digest.copy(hash = digest.hash xor 1)), emptyList(), big.expect.close),
                big.bulk,
            )
        assertTrue(verdict(flipped) is Verdict.Fails)
    }
}
