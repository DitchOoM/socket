@file:OptIn(RecordsRealBytes::class, com.ditchoom.buffer.InternalBufferApi::class, InternalOutcomeApi::class)

package com.ditchoom.sansio

import com.ditchoom.buffer.MiB
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.readText
import com.ditchoom.buffer.writeText
import com.ditchoom.outcome.End
import com.ditchoom.outcome.Failure
import com.ditchoom.outcome.FailureFacts
import com.ditchoom.outcome.InternalOutcomeApi
import com.ditchoom.outcome.LossCause
import com.ditchoom.outcome.Unavailable
import com.ditchoom.outcome.redialAdvice
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs

/**
 * What the v6 file adds to v5: the facts of a session's offline passes, and the number of its link in each fact about one. A v5 file has
 * one link at a time, so its facts are the link's that opened last. A build that knows only v5 names the version of a v6 file; one
 * that finds a v6 fact in a file that says v5 calls that file damaged.
 */
class RecordingFileV6Tests {
    private val memory = FileTestMemory()
    private val at = Where.Session("posts#1")

    private fun fileOf(vararg facts: ReplayFact): PlatformBuffer {
        val recorder = Recorder(1.MiB, WhenFull.Stop)
        for ((i, fact) in facts.withIndex()) recorder.add(Nanos(1_000L + i), fact)
        return recorder.recording().encode(memory, "posts/1", RealBytesOnCi.Allow).also { recorder.release() }
    }

    private val offline =
        listOf(
            QueuedCancelled(at, 3, QueuedCancel.Cancelled),
            QueuedCancelled(at, 4, QueuedCancel.LaneWasFaster),
            StoreAnswered(at, 1_025, Settlement.Done),
            StoreAnswered(at, 1_026, Settlement.Abandoned),
            OfflinePassBegan(at, Nanos(1_004), 7, TakenPlaces.None),
            OfflinePassEnded(at, 2),
        )

    @Test
    fun theFactsOfAnOfflinePassAreWrittenAndReadBack() {
        val file = fileOf(*offline.toTypedArray())
        assertEquals("socket-recording v10 ", file.slice(0, 21).readText(21))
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

    /** A file of format [version] whose body is [facts], each the bytes after its time (always 0): kind, session, fields. */
    private fun handMade(
        version: Int,
        vararg facts: List<Int>,
    ): PlatformBuffer {
        val head =
            "socket-recording v$version REAL-BYTES do not share\nbegan unknown\nconnections 1\nconnection x/1 unknown\n" +
                "facts ${facts.size} bytes 0\ncut none\n---\n"
        val out = memory.allocate((head.length + facts.sumOf { it.size + 1 } + TAIL).bytes)
        out.writeText(head)
        for (fact in facts) {
            out.writeByte(0)
            for (b in fact) out.writeByte(b.toByte())
        }
        var hash = RecordingWriter.FNV_BASIS
        for (i in 0 until out.position()) hash = RecordingWriter.fold(hash, out[i].toInt())
        for (i in 0 until 8) out.writeByte(((hash ushr (8 * i)) and 0xff).toByte())
        out.writeText("END\n")
        out.resetForRead()
        return out
    }

    private fun links(file: ReadBuffer): List<String> {
        val back = assertIs<ReadBack.Replayable>(RecordingFile.read(file, memory))
        return back.recorder
            .recording()
            .all
            .map { "${it.fact::class.simpleName} ${(it.fact as LinkFact).link}" }
            .also { back.release() }
    }

    private fun assertDamaged(
        file: PlatformBuffer,
        why: String,
    ) {
        val failure = assertIs<ReadBack.Unreadable>(RecordingFile.read(file, memory), why).failure
        assertEquals(why, assertIs<ReadFailure.Damaged>(failure).why)
        file.freeNativeMemory()
    }

    @Test
    fun aV5FilesFactsAreTheLinksThatOpenedLast() {
        val name = listOf(1, 's'.code)
        val v5 =
            handMade(
                5,
                listOf(FactKind.LINK_OPENED, 0) + name + listOf(0, 1, 't'.code),
                listOf(FactKind.FLUSH_BEGAN, 0, 0),
                listOf(FactKind.ROOM_GIVEN, 0, 64),
                listOf(FactKind.RELEASED, 0, 0, 4),
                listOf(FactKind.LINK_OPENED, 0, 0, 1, 't'.code),
                listOf(FactKind.WANTED, 0, WantCase.MORE),
            )
        assertEquals(listOf("LinkOpened 1", "FlushBegan 1", "RoomGiven 1", "Released 1", "LinkOpened 2", "Wanted 2"), links(v5))
        v5.freeNativeMemory()
        memory.assertNoneLive()
    }

    @Test
    fun everyFactAboutALinkKeepsItsNumberInTheFile() {
        val one = LinkNumber(1)
        val two = LinkNumber(2)
        val facts =
            listOf<ReplayFact>(
                LinkOpened(at, one, Nanos(1_000), RungName("tcp")),
                FlushBegan(at, one, Nanos(1_001)),
                LinkOpened(at, two, Nanos(1_002), RungName("tcp")),
                FlushBegan(at, two, Nanos(1_003)),
                RoomGiven(at, one, 64),
                CallsTaken(at, one, 3, TakenPlaces.None),
                LinkAnswered(at, one, 5, Put.Taken),
                BytesSent(at, one, EMPTY, 0),
                Arrived(at, one, Nanos(1_008), Mark.None, 0, EMPTY, 0),
                Wanted(at, one, Want.More),
                FlushEnded(at, two, 1, 2, 3, 4, Next.Idle),
                Released(at, one, 0, 4),
                LinkEnded(at, one, Nanos(1_012), End.PeerFinished),
            )
        val file = fileOf(*facts.toTypedArray())
        assertEquals(facts.map { "${it::class.simpleName} ${(it as LinkFact).link}" }, links(file))
        file.freeNativeMemory()
        memory.assertNoneLive()
    }

    @Test
    fun aFileWhoseLinksDoNotAddUpIsDamaged() {
        val opened = listOf(FactKind.LINK_OPENED, 0, 1, 's'.code)
        val rung = listOf(0, 1, 't'.code)
        assertDamaged(handMade(6, opened + 2 + rung), "link 2 opened after 0 links")
        assertDamaged(handMade(6, opened + 0 + rung), "link 0 opened after 0 links")
        assertDamaged(handMade(6, listOf(FactKind.FLUSH_BEGAN, 0, 1, 's'.code, 1, 0)), "a fact of kind 3 before any link opened")
        assertDamaged(handMade(5, listOf(FactKind.FLUSH_BEGAN, 0, 1, 's'.code, 0)), "a fact of kind 3 before any link opened")
        for (link in listOf(0, 2)) {
            assertDamaged(
                handMade(6, opened + 1 + rung, listOf(FactKind.FLUSH_BEGAN, 0, link, 0)),
                "a fact of link $link after 1 links opened",
            )
        }
        val again = listOf(FactKind.LINK_OPENED, 0, 1) + rung
        assertDamaged(handMade(6, opened + 1 + rung, again), "link 1 opened after 1 links")
        memory.assertNoneLive()
    }

    @Test
    fun aV5FileWithAFactOfV6IsDamaged() {
        for (kind in listOf(FactKind.QUEUED_CANCELLED, FactKind.STORE_ANSWERED, FactKind.OFFLINE_BEGAN, FactKind.OFFLINE_ENDED)) {
            assertDamaged(handMade(5, listOf(kind, 0, 1, 's'.code, 0, 0)), "a fact of kind $kind, which the file's version does not have")
        }
        memory.assertNoneLive()
    }

    /** A file of v6 is read as it was written, and a v7 kind of failure in one is damage, not a guess; v7 keeps the kind. */
    @Test
    fun aV6FileIsReadAndHoldsNoFailureOfV7() {
        val dialed = listOf(FactKind.DIAL_ANSWERED, 0, 1, 's'.code, 0)
        val lost = listOf(6, 9)
        val unavailable = listOf(10, 2, 'n'.code, 'o'.code)
        for (version in listOf(6, 7)) {
            for (failure in listOf(lost, unavailable)) {
                val file = handMade(version, dialed + failure)
                val end = theEnd(file)
                assertEquals(FailureFacts.Retry.Transient, adviceOf(end), "v$version $end")
                file.freeNativeMemory()
            }
        }
        for (failure in listOf(listOf(13, 9), listOf(14, 2, 'n'.code, 'o'.code))) {
            assertDamaged(handMade(6, dialed + failure), "a failure of kind ${failure[0]}, which the file's version does not have")
            val file = handMade(7, dialed + failure)
            assertEquals(FailureFacts.Retry.NotAsIs, adviceOf(theEnd(file)))
            file.freeNativeMemory()
        }
        memory.assertNoneLive()
    }

    /** The failure behind a lost link is a kind of v8: damage in a v7 file, kept in a v8 one. */
    @Test
    fun aV7FileHoldsNoCauseOfALostLink() {
        val dialed = listOf(FactKind.DIAL_ANSWERED, 0, 1, 's'.code, 0)
        val lostForACause = listOf(15, 9, 10, 2, 'n'.code, 'o'.code)
        assertDamaged(handMade(7, dialed + lostForACause), "a failure of kind 15, which the file's version does not have")
        val file = handMade(8, dialed + lostForACause)
        val cause = assertIs<LossCause.Failed>(assertIs<End.Lost>(theEnd(file)).cause)
        assertEquals("no", "${assertIs<Unavailable>(cause.failure)}")
        file.freeNativeMemory()
        memory.assertNoneLive()
    }

    /** What a v8 loss says of dialing again is its cause's kind, and nothing else in the file can say otherwise. */
    @Test
    fun aV8LossSaysWhatItsCausesKindSays() {
        val dialed = listOf(FactKind.DIAL_ANSWERED, 0, 1, 's'.code, 0)
        val says =
            mapOf(
                10 to FailureFacts.Retry.Transient,
                14 to FailureFacts.Retry.NotAsIs,
                11 to FailureFacts.Retry.NotAsIs,
                16 to FailureFacts.Retry.OnNetworkChange,
            )
        for ((cause, advice) in says) {
            val file = handMade(8, dialed + listOf(15, 9, cause, 2, 'n'.code, 'o'.code))
            assertEquals(advice, adviceOf(theEnd(file)), "a cause of kind $cause")
            file.freeNativeMemory()
        }
        memory.assertNoneLive()
    }

    private fun adviceOf(end: Failure): FailureFacts.Retry =
        when (end) {
            is End.Lost -> end.retry
            is Unavailable -> end.redialAdvice
            else -> error("$end")
        }

    private fun theEnd(file: ReadBuffer): Failure {
        val back = assertIs<ReadBack.Replayable>(RecordingFile.read(file, memory))
        return (
            back.recorder
                .recording()
                .all
                .single()
                .fact as DialAnswered
        ).end.also { back.release() }
    }

    private companion object {
        const val TAIL = 12
    }
}
