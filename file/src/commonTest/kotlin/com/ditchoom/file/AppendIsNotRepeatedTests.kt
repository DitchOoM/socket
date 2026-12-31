@file:OptIn(InternalIoApi::class)

package com.ditchoom.file

import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.toReadBuffer
import com.ditchoom.file.path.FilePath
import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.testkit.FakeFileSystem
import com.ditchoom.outcome.Failure
import com.ditchoom.outcome.FailureKind
import com.ditchoom.outcome.Outcome
import com.ditchoom.outcome.Retry
import com.ditchoom.outcome.UserAction
import com.ditchoom.outcome.retry
import com.ditchoom.testshared.pathOf
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs

/** An append that stopped half way never says "again soon", whatever stopped it: a part of the record is in the file. */
class AppendIsNotRepeatedTests {
    private val log = FilePath.of("/log").fold({ it }, { error("$it") })

    /** A disk that takes only [part] of a record and is then busy. */
    private class HalfWay(
        val disk: FakeFileSystem,
        val part: String,
    ) : FileEngine by disk {
        var appends = 0

        override suspend fun openAppend(
            path: FilePath,
            create: Create,
        ): Outcome<AppendScope, Failure> = disk.openAppend(path, create).fold({ Outcome.ok(Torn(it)) }, { Outcome.failed(it) })

        private inner class Torn(
            private val file: AppendScope,
        ) : AppendScope by file {
            override suspend fun append(
                from: ReadBuffer,
                durability: Durability,
            ): Outcome<FilePosition, Failure> {
                appends++
                return file.append(part.toReadBuffer(), durability).fold(
                    { Outcome.failed(appendFailure(it, part.length.bytes, FileFailure.Busy)) },
                    { Outcome.failed(it) },
                )
            }
        }
    }

    @Test
    fun anAppendThatStoppedHalfWayIsMadeOnceAndDoesNotInviteAnother() =
        runTest {
            val engine = HalfWay(FakeFileSystem(), part = "rec")
            val why = FileSystem(engine).append(log) { append("record".toReadBuffer()) }.fold({ error("whole") }, { it })
            val torn = assertIs<FileFailure.AppendFailed>(why)
            assertEquals<FailureKind>(FailureKind.busy, torn.why.kind)
            assertEquals<FailureKind>(FailureKind.wrongCall, torn.kind)
            assertEquals<Retry>(Retry.NotAsIs, torn.kind.retry)
            assertEquals(1, engine.appends)
            assertEquals("rec", engine.disk.text(pathOf("/log")))
            assertEquals(3.bytes, torn.stored, "from here on the caller goes on")
        }

    @Test
    fun whatAPersonMustDoIsStillSaidOfIt() {
        val full = appendFailure(FilePosition.Start, 3.bytes, FileFailure.NoSpace(3.bytes))
        assertEquals<FailureKind>(FailureKind.needsUser(UserAction.FreeSpace), full.kind)
    }
}
