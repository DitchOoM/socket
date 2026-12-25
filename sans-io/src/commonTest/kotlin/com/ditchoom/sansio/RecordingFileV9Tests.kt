package com.ditchoom.sansio

import com.ditchoom.buffer.KiB
import com.ditchoom.buffer.MiB
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.writeText
import com.ditchoom.outcome.EndCode
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.time.Duration.Companion.seconds

/** Format 9: the order in which a turn took its calls, when a close was seen, who began to leave, and what a recording lacks or lost. */
@OptIn(RecordsRealBytes::class)
class RecordingFileV9Tests {
    private val memory = FileTestMemory()
    private val at = Where.Session("toy#1")
    private val link = LinkNumber(1)

    private fun words(vararg places: Pair<Long, Int>) =
        TakenPlaces(LongArray(places.size) { TakenPlaces.wordOf(places[it].first, places[it].second) })

    private fun read(file: ReadBuffer) = assertIs<ReadBack.Replayable>(RecordingFile.read(file, memory))

    @Test
    fun whatALaneTookAndSawIsWrittenAndReadBack() {
        val recorder = Recorder(1.MiB, WhenFull.Stop)
        val taken = words(7L to TakenPlaces.RAN, 3L to TakenPlaces.PASSED_OVER, 5L to TakenPlaces.GIVEN_UP)
        val facts =
            listOf(
                LinkOpened(at, link, Nanos(1), RungName("t")),
                CallsTaken(at, link, 3, taken),
                CloseSeen(at, link, 2.seconds, EndCode.None),
                Leaving(at, 12),
                OfflinePassBegan(at, Nanos(1), 2, words(9L to TakenPlaces.RAN, 8L to TakenPlaces.RAN)),
            )
        for (fact in facts) recorder.add(Nanos(0), fact)
        val file = recorder.recording().encode(memory, "toy/1", RealBytesOnCi.Allow)
        val back = read(file)
        assertEquals(
            facts.drop(1).map { "$it" },
            back.recorder
                .recording()
                .all
                .drop(1)
                .map { "${it.fact}" },
        )
        assertEquals("7:Ran 3:PassedOver 5:GivenUp", "$taken")
        assertEquals(Lacks.None, back.recorder.recording().lacks)
        back.release()
        file.freeNativeMemory()
        recorder.release()
        memory.assertNoneLive()
    }

    @Test
    fun aFileOfAnOlderFormatSaysWhatItLacksAndGoesOnSayingItWhenItIsWrittenAgain() {
        for (version in RecordingFile.OLDEST until 9) {
            val file = handMade(version, "cut none\n")
            val old = read(file)
            val lacks = old.recorder.recording().lacks
            assertEquals(Lack.All, List(lacks.size) { lacks[it] }, "v$version")
            val again = old.encode(memory, RealBytesOnCi.Allow)
            val now = read(again)
            assertEquals(lacks, now.recorder.recording().lacks)
            for (one in listOf(old, now)) one.release()
            for (one in listOf(file, again)) one.freeNativeMemory()
        }
        memory.assertNoneLive()
    }

    @Test
    fun aLacksLineThatThisBuildDoesNotKnowIsDamageAndNotAWholeRecording() {
        val lines =
            mapOf(
                "" to "no lacks line",
                "lacks some\n" to "a lack this build does not know",
                "lacks call-order own-asks\n" to "the lacks line",
                "lacks call-order call-order\n" to "the lacks line",
            )
        for ((line, why) in lines) {
            val file = handMade(9, "cut none\n$line")
            val failure = assertIs<ReadBack.Unreadable>(RecordingFile.read(file, memory), line).failure
            assertEquals(why, assertIs<ReadFailure.Damaged>(failure).why)
            file.freeNativeMemory()
        }
        val whole = handMade(9, "cut none\nlacks own-asks call-order\n")
        assertEquals(
            "the client's own resets, goodbyes and pings; the order in which the machine took calls submitted at once; " +
                "the turns in which the lane had stopped reading",
            read(whole).let { back ->
                "${back.recorder.recording().lacks}".also { back.release() }
            },
        )
        whole.freeNativeMemory()
        memory.assertNoneLive()
    }

    @Test
    fun aCutSaysHowMuchWasLostAfterItAndTheFileKeepsIt() {
        val recorder = Recorder(1.KiB, WhenFull.Stop)
        repeat(recorder.capacity) { recorder.add(Nanos(it.toLong()), Reserved(at, it.toLong())) }
        assertEquals(Handed.Whole, recorder.recording().handed)
        recorder.add(Nanos(50), Reserved(at, 50))
        recorder.refuse(Nanos(51), 700)
        recorder.refuse(Nanos(52), 0)
        val cut = assertIs<Handed.CutAt>(recorder.recording().handed)
        assertEquals(Nanos(50) to Lost(3, 700), cut.time to cut.lost)
        val file = recorder.recording().encode(memory, "toy/1", RealBytesOnCi.Allow)
        val back = read(file)
        assertEquals(cut.lost, assertIs<Handed.CutAt>(back.recorder.recording().handed).lost)
        back.release()
        file.freeNativeMemory()
        recorder.release()
        memory.assertNoneLive()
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
