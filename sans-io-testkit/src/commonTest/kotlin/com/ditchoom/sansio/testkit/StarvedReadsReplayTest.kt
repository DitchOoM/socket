@file:OptIn(RecordsRealBytes::class)

package com.ditchoom.sansio.testkit

import com.ditchoom.buffer.MiB
import com.ditchoom.outcome.EndCode
import com.ditchoom.sansio.RealBytesOnCi
import com.ditchoom.sansio.Recorder
import com.ditchoom.sansio.RecordsRealBytes
import com.ditchoom.sansio.Replaying
import com.ditchoom.sansio.WhenFull
import com.ditchoom.sansio.encode
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration

/**
 * What the machine's outlet says of reads ([com.ditchoom.sansio.Outlet.readsStarved]) changes what it writes, so a recording keeps it and a
 * replay says the same in the same turn: the lane that records must not hide it from the machine, and the replay must not drop it.
 */
class StarvedReadsReplayTest {
    private val memory = LiveBuffers()
    private val clock = VirtualClock()
    private val recorder: Recorder<com.ditchoom.sansio.FromStart> = Recorder(1.MiB, WhenFull.Stop)

    private fun record(): Pair<String, com.ditchoom.buffer.PlatformBuffer> {
        val transport = VirtualTransport(clock, memory).also { it.replaying = Replaying.of(recorder, clock, memory) }
        val echoes = Echoes()
        val session = echoes.session()
        session.startOn(transport)
        val link = transport.open()
        link.feed("abcd")
        link.starveReads(true)
        transport.advance(100)
        link.starveReads(false)
        transport.advance(100)
        session.close(Duration.ZERO, EndCode.None)
        val log = "${echoes.log}"
        val file = recorder.recording().encode(memory, "echo/1", RealBytesOnCi.Allow)
        recorder.release()
        return log to file
    }

    @Test
    fun theMachineOfARecordedSessionSeesThatReadsStoppedAndAReplayMakesItSeeItAgain() {
        val (live, file) = record()
        assertTrue(live.contains("S;"), "the recorded session's machine saw reads stopped: $live")
        val again = Echoes()
        replayTest(recordingOf(file), again, memory) { played ->
            played.assertSameAsRecorded()
            assertEquals(live, "${again.log}", "the replay's machine did what the live one did")
        }
        file.freeNativeMemory()
        memory.assertNoneLive()
    }
}
