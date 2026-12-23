package com.ditchoom.file

import com.ditchoom.buffer.bytes
import com.ditchoom.outcome.Failure
import kotlin.test.assertEquals
import kotlin.test.assertIs

/** Why an append failed of whose bytes [stored] landed, from [at] on; the failure says both, or is the reason itself when none did. */
internal fun Failure.ofAppend(
    at: Long,
    stored: Int,
): Failure {
    if (stored == 0) return this
    val told = assertIs<FileFailure.AppendFailed>(this)
    assertEquals(at, told.at.fromStart)
    assertEquals(stored.bytes, told.stored)
    return told.why
}
