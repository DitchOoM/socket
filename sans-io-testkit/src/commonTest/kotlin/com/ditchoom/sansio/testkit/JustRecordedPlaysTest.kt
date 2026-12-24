@file:Suppress("ktlint:standard:backing-property-naming") // `val _ =` drops an answer on purpose
@file:OptIn(RecordsRealBytes::class)

package com.ditchoom.sansio.testkit

import com.ditchoom.buffer.MiB
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.outcome.End
import com.ditchoom.outcome.EndCode
import com.ditchoom.outcome.LossKind
import com.ditchoom.sansio.FromStart
import com.ditchoom.sansio.Nanos
import com.ditchoom.sansio.RealBytesOnCi
import com.ditchoom.sansio.Reconnect
import com.ditchoom.sansio.ReconnectDecide
import com.ditchoom.sansio.ReconnectDecision
import com.ditchoom.sansio.Recorder
import com.ditchoom.sansio.RecordsRealBytes
import com.ditchoom.sansio.Replaying
import com.ditchoom.sansio.Seq
import com.ditchoom.sansio.Session
import com.ditchoom.sansio.WhenFull
import com.ditchoom.sansio.encode
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/**
 * What a session just recorded is played at once and must follow the recording exactly: for seeds of callers that take their places in one
 * order and submit in another, that give up before, while and after the lane ran them, of closes, links lost and opened again.
 */
class JustRecordedPlaysTest {
    private val memory = LiveBuffers()
    private val clock = VirtualClock()
    private val recorder: Recorder<FromStart> = Recorder(4.MiB, WhenFull.Stop)

    private fun echoes() = Echoes(Reconnect.with(ReconnectDecide { _, _, now -> ReconnectDecision.retryAt(Nanos(now.raw + 50)) }))

    private fun Echoes.place(
        session: Session,
        text: String,
    ): Seq {
        val say = Say(session, session.driven.at, text)
        session.reserve(say, { error("full") }, { error("ended") }) { say.seq = it }
        return say.seq
    }

    private fun scene(random: Random) {
        val transport = VirtualTransport(clock, memory).also { it.replaying = Replaying.of(recorder, clock, memory) }
        val old = echoes()
        val session = old.session()
        session.startOn(transport)
        var link = transport.open()
        val placed = ArrayList<Seq>()
        val submitted = ArrayList<Seq>()
        repeat(40) {
            when (random.nextInt(9)) {
                0, 1, 2 -> placed += old.place(session, "line $it")
                3, 4 -> {
                    if (placed.isNotEmpty()) {
                        submitted +=
                            placed.removeAt(random.nextInt(placed.size)).also { seq -> session.submit(seq).let { } }
                    }
                }
                5 -> {
                    val all = placed + submitted
                    if (all.isNotEmpty()) all.random(random).also { seq -> placed.remove(seq) }.let { seq -> session.abandon(seq).let { } }
                }
                6 -> {
                    val all = placed + submitted
                    if (all.isNotEmpty()) {
                        all
                            .random(random)
                            .also { seq ->
                                placed.remove(seq)
                            }.let { seq -> session.cancelQueued(seq).let { } }
                    }
                }
                7 -> link.feed(listOf("abcd", "KEEP", "abcdefg!").random(random))
                else ->
                    if (random.nextInt(4) == 0) {
                        link.end(End.Lost(LossKind.NetworkGone))
                        transport.advance(50)
                        link = transport.open()
                    } else {
                        transport.advance(random.nextLong(1, 130))
                    }
            }
        }
        session.close(if (random.nextBoolean()) Duration.ZERO else 1.seconds, EndCode.None)
        if (!link.isEnded) link.end(End.PeerFinished)
    }

    @Test
    fun whateverCallersDid_theReplayFollowsTheRecording() {
        for (seed in 0 until 300) {
            val test = JustRecordedPlaysTest()
            test.scene(Random(seed))
            val file = test.recorder.recording().encode(memory, "echo/1", RealBytesOnCi.Allow)
            replayTest(
                recordingOf(file),
                echoes(),
                memory,
            ) { played -> assertEquals(ReplayResult.Same, played.result, "seed $seed: $played") }
            test.recorder.release()
            file.freeNativeMemory()
        }
        memory.assertNoneLive()
    }

    /** Two places taken in one order and submitted in the other: the machine wrote the second line first. */
    private fun swapped(): PlatformBuffer {
        val transport = VirtualTransport(clock, memory).also { it.replaying = Replaying.of(recorder, clock, memory) }
        val old = echoes()
        val session = old.session()
        session.startOn(transport)
        val link = transport.open()
        val first = old.place(session, "first")
        val second = old.place(session, "second line")
        val _ = session.submit(second)
        val _ = session.submit(first)
        transport.advance(10)
        session.close(Duration.ZERO, EndCode.None)
        if (!link.isEnded) link.end(End.PeerFinished)
        return recorder.recording().encode(memory, "echo/1", RealBytesOnCi.Allow).also { recorder.release() }
    }

    @Test
    fun aRecordingThatLacksTheOrderIsSaidToLackIt_andDiffersOnlyForThat() {
        val whole = swapped()
        replayTest(recordingOf(whole), echoes(), memory) { it.assertSameAsRecorded() }
        val file = lacking(whole)
        replayTest(recordingOf(file), echoes(), memory) { played ->
            val result = assertIs<ReplayResult.Different>(played.result, "$played")
            assertTrue("recorded without: the order in which the machine took calls submitted at once" in "$result", "$result")
        }
        whole.freeNativeMemory()
        file.freeNativeMemory()
        memory.assertNoneLive()
    }

    /** [file] with a header that says it lacks the order of calls, and the checksum that is right for that. */
    private fun lacking(file: PlatformBuffer): PlatformBuffer {
        val was = "lacks nothing\n".encodeToByteArray()
        val at = (0 until file.limit() - was.size).first { i -> was.indices.all { file[i + it] == was[it] } }
        val bytes =
            ByteArray(at) { file[it] } + "lacks call-order\n".encodeToByteArray() +
                ByteArray(file.limit() - TAIL - at - was.size) { file[at + was.size + it] }
        var hash = 0xcbf29ce484222325uL
        for (b in bytes) hash = (hash xor b.toUByte().toULong()) * 0x100000001b3uL
        val out = memory.allocate((bytes.size + TAIL).bytes)
        for (b in bytes) out.writeByte(b)
        for (i in 0 until 8) out.writeByte((hash shr (8 * i)).toByte())
        for (c in "END\n") out.writeByte(c.code.toByte())
        out.resetForRead()
        return out
    }

    private companion object {
        /** The checksum and the end mark. */
        const val TAIL = 12
    }
}
