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
        record.settle(Outcome.ok(Durability.Flushed)).fold({ }, { error("$it") })
        record.soFar().fold({ }, { error("$it") })
        val first = assertIs<FileFailure.SyncFailed>(record.settle(Outcome.failed(FileFailure.Os(OsCode(5)))).why())
        assertEquals(OsCode(5), assertIs<FileFailure.Os>(first.why).code)
        assertSame(first, record.settle(Outcome.failed(FileFailure.ReadOnlyVolume)).why())
        assertSame(first, record.soFar().why())
    }

    @Test
    fun aClosedFileIsNotAFailedSync() {
        val record = SyncRecord()
        assertSame(FileFailure.Closed, record.settle(Outcome.failed(FileFailure.Closed)).why())
        record.soFar().fold({ }, { error("$it") })
    }
}
