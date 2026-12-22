@file:OptIn(RecordsRealBytes::class, com.ditchoom.buffer.InternalBufferApi::class)

package com.ditchoom.sansio

import com.ditchoom.buffer.MiB
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.readText
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs

/**
 * What the v6 file adds to v5: the facts of a session's offline passes, and nothing else, so a v5 file is read as it always was. A
 * build that knows only v5 names the version of a v6 file; one that finds a v6 fact in a file that says v5 calls that file damaged.
 */
class RecordingFileV6Tests {
    private val memory = FileTestMemory()
    private val at = Where.Session("posts#1")

    private fun fileOf(vararg facts: ReplayFact): PlatformBuffer {
        val recorder = Recorder(1.MiB, WhenFull.Stop)
        for ((i, fact) in facts.withIndex()) recorder.add(Nanos(1_000L + i), fact)
        return recorder.recording().encode(memory, "posts/1", RealBytesOnCi.Allow).also { recorder.release() }
    }

    /** [file] saying it is a v5 one, with a checksum that is right for that. */
    private fun asV5(file: ReadBuffer): PlatformBuffer {
        val size = file.limit()
        val out = memory.allocate(size.bytes)
        for (i in 0 until size) out.writeByte(if (i == VERSION_AT) '5'.code.toByte() else file[i])
        var hash = RecordingWriter.FNV_BASIS
        for (i in 0 until size - TAIL) hash = RecordingWriter.fold(hash, out[i].toInt())
        for (i in 0 until 8) out[size - TAIL + i] = ((hash ushr (8 * i)) and 0xff).toByte()
        out.resetForRead()
        return out
    }

    private val offline =
        listOf(
            QueuedCancelled(at, 3, QueuedCancel.Cancelled),
            QueuedCancelled(at, 4, QueuedCancel.LaneWasFaster),
            StoreAnswered(at, 1_025, Settlement.Done),
            StoreAnswered(at, 1_026, Settlement.Abandoned),
            OfflinePassBegan(at, Nanos(1_004), 7),
            OfflinePassEnded(at, 2),
        )

    @Test
    fun theFactsOfAnOfflinePassAreWrittenAndReadBack() {
        val file = fileOf(*offline.toTypedArray())
        assertEquals("socket-recording v6 ", file.slice(0, 20).readText(20))
        val back = assertIs<ReadBack.Replayable>(RecordingFile.read(file, memory))
        val facts = back.recorder.recording().all
        // The file's time zero is its first fact, which was told at 1000.
        val began = assertIs<OfflinePassBegan>(facts[4].fact)
        assertEquals(4L to 7, began.now.raw to began.taking)
        val cancels = facts.map { it.fact }.filterIsInstance<QueuedCancelled>()
        assertEquals(listOf(3L, 4L), cancels.map { it.seq })
        assertEquals(listOf(QueuedCancel.Cancelled, QueuedCancel.LaneWasFaster), cancels.map { it.cancel })
        val answers = facts.map { it.fact }.filterIsInstance<StoreAnswered>()
        assertEquals(listOf(1_025L, 1_026L), answers.map { it.place })
        assertEquals(listOf(Settlement.Done, Settlement.Abandoned), answers.map { it.how })
        assertEquals(2, assertIs<OfflinePassEnded>(facts[5].fact).settled)
        back.release()
        file.freeNativeMemory()
        memory.assertNoneLive()
    }

    @Test
    fun aV5FileIsReadFactForFact() {
        val file = fileOf(Reserved(at, 1), Abandoned(at, 1, Settle.Settled), LinkOpened(at, Nanos(1_002), RungName("tcp")))
        val v5 = asV5(file)
        assertEquals("socket-recording v5 ", v5.slice(0, 20).readText(20))
        val back = assertIs<ReadBack.Replayable>(RecordingFile.read(v5, memory))
        val same = assertIs<ReadBack.Replayable>(RecordingFile.read(file, memory))
        val facts = back.recorder.recording().all
        val expected = same.recorder.recording().all
        assertEquals(3, facts.size)
        assertEquals(expected.map { "$it" }, facts.map { "$it" })
        back.release()
        same.release()
        v5.freeNativeMemory()
        file.freeNativeMemory()
        memory.assertNoneLive()
    }

    @Test
    fun aV5FileWithAFactOfV6IsDamaged() {
        for (fact in offline) {
            val file = fileOf(fact)
            val v5 = asV5(file)
            assertIs<ReadFailure.Damaged>(assertIs<ReadBack.Unreadable>(RecordingFile.read(v5, memory), "$fact").failure)
            v5.freeNativeMemory()
            file.freeNativeMemory()
        }
        memory.assertNoneLive()
    }

    private companion object {
        const val VERSION_AT = "socket-recording v".length
        const val TAIL = 12
    }
}
