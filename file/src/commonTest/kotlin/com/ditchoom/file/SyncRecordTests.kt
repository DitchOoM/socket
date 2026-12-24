package com.ditchoom.file

import com.ditchoom.io.OsCode
import com.ditchoom.outcome.Outcome
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertSame

/** The one rule every engine takes its answer from: a failed sync is the last word on the open file. */
class SyncRecordTests {
    private fun Outcome<*>.why() = fold({ error("sound") }, { it })

    @Test
    fun theFirstFailureIsKeptAndNoLaterSuccessCoversIt() {
        val record = SyncRecord()
        record.settle(Durability.Flushed, Outcome.ok(Durability.Flushed)).fold({ }, { error("$it") })
        record.soFar().fold({ }, { error("$it") })
        val first = assertIs<FileFailure.SyncFailed>(record.settle(Durability.Flushed, Outcome.failed(FileFailure.Os(OsCode(5)))).why())
        assertEquals(OsCode(5), assertIs<FileFailure.Os>(first.why).code)
        assertSame(first, record.settle(Durability.Flushed, Outcome.failed(FileFailure.ReadOnlyVolume)).why())
        assertSame(first, record.soFar().why())
    }

    @Test
    fun aLevelBelowTheOneAskedForIsNeverASuccessAndTheFileGoesOn() {
        for (asked in Durability.entries) {
            for (reached in Durability.entries) {
                val record = SyncRecord()
                val answer = record.settle(asked, Outcome.ok(reached))
                if (reached >= asked) {
                    assertEquals(reached, answer.fold({ it }, { error("$it") }))
                } else {
                    val why = assertIs<FileFailure.NotDurable>(answer.why())
                    assertEquals(listOf(asked, reached), listOf(why.asked, why.reached))
                }
                record.soFar().fold({ }, { error("$it") })
            }
        }
    }

    @Test
    fun aClosedFileIsNotAFailedSync() {
        val record = SyncRecord()
        assertSame(FileFailure.Closed, record.settle(Durability.Flushed, Outcome.failed(FileFailure.Closed)).why())
        record.soFar().fold({ }, { error("$it") })
    }
}
