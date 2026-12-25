package com.ditchoom.sansio

import com.ditchoom.buffer.MiB
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.writeText
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs

/** Format 10: the turns in which the lane had stopped reading ([ReadsStarved]). A file older than 10 lacks them and still plays. */
@OptIn(RecordsRealBytes::class)
class RecordingFileV10Tests {
    private val memory = FileTestMemory()
    private val at = Where.Session("toy#1")
    private val link = LinkNumber(1)

    private fun read(file: ReadBuffer) = assertIs<ReadBack.Replayable>(RecordingFile.read(file, memory))

    @Test
    fun aTurnInWhichReadsWereStoppedIsWrittenAndReadBack() {
        val recorder = Recorder(1.MiB, WhenFull.Stop)
        val facts =
            listOf(
                LinkOpened(at, link, Nanos(1), RungName("t")),
                FlushBegan(at, link, Nanos(2)),
                ReadsStarved(at, link),
                RoomGiven(at, link, 64),
            )
        for (fact in facts) recorder.add(Nanos(0), fact)
        val file = recorder.recording().encode(memory, "toy/1", RealBytesOnCi.Allow)
        val back = read(file)
        assertEquals(
            facts.map { "$it" },
            back.recorder
                .recording()
                .all
                .map { "${it.fact}" },
        )
        assertEquals(Lacks.None, back.recorder.recording().lacks)
        back.release()
        file.freeNativeMemory()
        recorder.release()
        memory.assertNoneLive()
    }

    @Test
    fun aFileOfFormat9SaysItLacksTheStarvedTurnsWhateverItsLineSaysAndAFileBeforeItLacksEverything() {
        val nine = handMade(9, "cut none\nlacks nothing\n")
        val old = read(nine)
        val lacks = old.recorder.recording().lacks
        assertEquals(listOf(Lack.StarvedReads), List(lacks.size) { lacks[it] })
        val again = read(old.encode(memory, RealBytesOnCi.Allow))
        assertEquals(lacks, again.recorder.recording().lacks)
        old.release()
        again.release()
        nine.freeNativeMemory()
        val eight = handMade(8, "cut none\n")
        val older = read(eight)
        assertEquals(
            Lack.All,
            List(
                older.recorder
                    .recording()
                    .lacks.size,
            ) { older.recorder.recording().lacks[it] },
        )
        older.release()
        eight.freeNativeMemory()
    }

    /** A file of [version] with one fact, whose header ends with [tail]. */
    private fun handMade(
        version: Int,
        tail: String,
    ): PlatformBuffer {
        val head =
            "socket-recording v$version REAL-BYTES do not share\nbegan unknown\nconnections 1\nconnection x/1 unknown\n" +
                "facts 1 bytes 0\n$tail---\n"
        val fact = listOf(0, FactKind.RESERVED, 0, 1, 's'.code, 4)
        val out = memory.allocate((head.length + fact.size + 12).bytes)
        out.writeText(head)
        for (b in fact) out.writeByte(b.toByte())
        var hash = RecordingWriter.FNV_BASIS
        for (i in 0 until out.position()) hash = RecordingWriter.fold(hash, out[i].toInt())
        for (i in 0 until 8) out.writeByte(((hash ushr (8 * i)) and 0xff).toByte())
        out.writeText("END\n")
        out.resetForRead()
        return out
    }
}
