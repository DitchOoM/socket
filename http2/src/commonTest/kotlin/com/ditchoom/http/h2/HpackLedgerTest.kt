package com.ditchoom.http.h2

import com.ditchoom.sansio.testkit.conformance.CaseId
import com.ditchoom.sansio.testkit.conformance.ConformanceTable
import com.ditchoom.sansio.testkit.conformance.Ledger
import com.ditchoom.sansio.testkit.conformance.LedgerSuite
import com.ditchoom.sansio.testkit.conformance.ledger

/**
 * http2jp/hpack-test-case, every story of the vendored corpus (the pinned list, from its zip): the stories of the three
 * selected encoders are rows of the HPACK table, and the rest are decoded by [HpackVectorTest], which reads the zip with
 * java.util.zip (no portable resource loading on Kotlin/Native or JS) and so runs on the JVM only. Every story of the corpus is
 * therefore decoded somewhere, and the pinned list says which where.
 */
internal class HpackLedgerTest : LedgerSuite() {
    override val tables: List<ConformanceTable<*>> = listOf(HpackConformanceTest())

    override val ledger: Ledger =
        ledger("hpack-test-case", hpackAllStories) {
            val rows = hpackStoryVectors.map { CaseId.HpackStory(it.encoder, it.story) }.toSet()
            for (id in hpackAllStories) {
                if (id in rows) {
                    inProcess("hpack", id)
                } else {
                    inTests(id, "HpackVectorTest#everyStoryOfEveryEncoderDecodes")
                }
            }
        }
}
