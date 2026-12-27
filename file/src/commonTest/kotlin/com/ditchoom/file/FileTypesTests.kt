package com.ditchoom.file

import com.ditchoom.buffer.bytes
import com.ditchoom.file.path.FilePath
import com.ditchoom.io.DescriptorExhaustion
import com.ditchoom.io.DescriptorLimit
import com.ditchoom.io.DescriptorTable
import com.ditchoom.io.OsCode
import com.ditchoom.outcome.FailureKind
import com.ditchoom.outcome.UserAction
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

class FileTypesTests {
    private fun path(text: String): FilePath = FilePath.of(text).fold({ it }, { error("$it") })

    @Test
    fun aPositionPlusASizeIsAPositionAndTwoPositionsMakeASize() {
        val at = FilePosition.Start + 3.bytes
        assertEquals(3L, at.fromStart)
        assertEquals(10.bytes, (FilePosition.Start + 13.bytes) - at)
        assertTrue(at < FilePosition.Start + 4.bytes)
        assertEquals(FilePosition.Start, at.backBy(100.bytes), "no place is before the start")
        assertNull(FilePosition.ofOrNull(-1))
        assertEquals(5L, FilePosition.ofOrNull(5)?.fromStart)
        assertEquals(3_000_000_000L, (FilePosition.Start + 3_000_000_000L.bytes).fromStart, "a position passes 2 GiB")
    }

    @Test
    fun aPositionCannotBeNegativeOrWrap() {
        assertFailsWith<ArithmeticException> { FilePosition.endOf(com.ditchoom.buffer.ByteCount.MAX) + 1.bytes }
    }

    @Test
    fun aReadIsBytesOrTheEndInOneNumber() {
        assertEquals(7, ReadAt.got(7).count)
        assertTrue(ReadAt.End.isEnd)
        assertEquals(0, ReadAt.End.count)
        assertFailsWith<IllegalArgumentException> { ReadAt.got(0) }
    }

    @Test
    fun everyFailureIsInOneBranchAndNamesNoString() {
        val p = path("/x")
        val kinds: Map<Any, FailureKind> =
            mapOf(
                FileFailure.NotFound(p) to FailureKind.declined,
                FileFailure.AlreadyExists(p) to FailureKind.declined,
                FileFailure.AccessDenied(p) to FailureKind.declined,
                FileFailure.WrongKind(p, FileKind.Directory) to FailureKind.declined,
                FileFailure.NotEmpty(p) to FailureKind.declined,
                FileFailure.ReadOnlyVolume to FailureKind.declined,
                FileFailure.CrossDevice(p, p) to FailureKind.wrongCall,
                FileFailure.Unsupported(FileFeature.FileSystem) to FailureKind.wrongCall,
                FileFailure.Closed to FailureKind.stopped,
                FileFailure.NoSpace(3.bytes) to FailureKind.needsUser(UserAction.FreeSpace),
                FileFailure.OutOfDescriptors(DescriptorExhaustion(DescriptorTable.Process, DescriptorLimit.Soft(256))) to
                    FailureKind.busy,
                FileFailure.Busy to FailureKind.busy,
                FileFailure.Os(OsCode(5)) to FailureKind.unexpected,
                FileFailure.PlatformSaid("the volume went away") to FailureKind.unexpected,
            )
        for ((failure, kind) in kinds) assertEquals(kind, assertIs<FileFailure>(failure).kind, "$failure")
        assertEquals("Failure/FileFailure.Os(code=OsCode(5))", FileFailure.Os(OsCode(5)).toString())
        assertEquals(
            "Failure/FileFailure.PlatformSaid(detail=the volume went away)",
            FileFailure.PlatformSaid("the volume went away").toString(),
        )
        assertEquals(3.bytes, FileFailure.NoSpace(3.bytes).written)
    }
}
