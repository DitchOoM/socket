package com.ditchoom.http.h3

import com.ditchoom.sansio.testkit.conformance.CaseId
import com.ditchoom.sansio.testkit.conformance.ConformanceTable
import com.ditchoom.sansio.testkit.conformance.Ledger
import com.ditchoom.sansio.testkit.conformance.LedgerSuite
import com.ditchoom.sansio.testkit.conformance.ledger

/**
 * qpackers/qifs, every encoded file of its current format (`encoded/qpack-06`, 530 files from ls-qpack, nghttp3, F5,
 * proxygen, qthingey, quinn, the RFC 9204 examples and the draft's) and its 12 malformed inputs (`encoded/errors`): the
 * selected files are rows of the QPACK qif table, and the rest are decoded by [QpackQifCorpusTest], which reads the pinned
 * checkout (no portable resource loading on Kotlin/Native or JS) and so runs on the JVM only. Every file of the corpus is
 * therefore decoded somewhere, and the pinned list says which where. The earlier drafts' directories (`qpack-02`,
 * `qpack-03`) are other wire formats and are not on the list.
 */
internal class QpackLedgerTest : LedgerSuite() {
    override val tables: List<ConformanceTable<*>> = listOf(QpackQifConformanceTest())

    override val ledger: Ledger =
        ledger("qifs", qifAllFiles) {
            val rows = qifVectors.map { CaseId.Qif(QIFS_DRAFT, it.encoder, it.file) }.toSet()
            for (id in qifAllFiles) {
                if (id in rows) {
                    inProcess("qpack-qif", id)
                } else {
                    inTests(id, "QpackQifCorpusTest#everyFileOfTheCorpusDecodesToItsHeaderLists")
                }
            }
        }
}
