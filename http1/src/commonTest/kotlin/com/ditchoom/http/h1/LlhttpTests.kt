package com.ditchoom.http.h1

import com.ditchoom.sansio.testkit.conformance.ConformanceTable
import com.ditchoom.sansio.testkit.conformance.Ledger
import com.ditchoom.sansio.testkit.conformance.LedgerSuite
import com.ditchoom.sansio.testkit.conformance.NaReason
import com.ditchoom.sansio.testkit.conformance.WorkBudget
import com.ditchoom.sansio.testkit.conformance.ledger

/** llhttp's request cases against our server: every one that runs llhttp's strict parser, at every split. */
internal class LlhttpRequestTest : LlhttpTable("llhttp-request", "request") {
    override val workBudget get() = WorkBudget(base = 24, perByte = 6, squaredPermille = 700)

    override fun run(steps: List<com.ditchoom.sansio.testkit.conformance.Step>): WireTrace = serverTrace(steps)
}

/** llhttp's response cases against our client, at every split. */
internal class LlhttpResponseTest : LlhttpTable("llhttp-response", "response") {
    override val workBudget get() = WorkBudget(base = 24, perByte = 5, squaredPermille = 720)

    override fun run(steps: List<com.ditchoom.sansio.testkit.conformance.Step>): WireTrace = clientTrace(steps)
}

/**
 * llhttp's own test corpus (`test/request`, `test/response`): the pinned list is every case of those markdown files. The cases
 * that run its strict request or response parser are rows of the tables above; the rest test switches of llhttp's API that
 * this stack has no counterpart of (the lenient flags that relax a rule on purpose, pausing a callback, skipping a body, and
 * `llhttp_finish`).
 */
internal class LlhttpLedgerTest : LedgerSuite() {
    override val tables: List<ConformanceTable<*>> = listOf(LlhttpRequestTest(), LlhttpResponseTest())

    override val ledger: Ledger =
        ledger("llhttp", llhttpPinned) {
            for (v in llhttpVectors) {
                when (v.kind) {
                    "request" -> inProcess("llhttp-request", v.id)
                    "response" -> inProcess("llhttp-response", v.id)
                    else -> notApplicable(v.id, NaReason.FeatureNotOffered)
                }
            }
        }
}
