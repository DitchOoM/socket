@file:OptIn(RecordsRealBytes::class)

package com.ditchoom.sansio.testkit

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.MiB
import com.ditchoom.buffer.managed
import com.ditchoom.outcome.EndCode
import com.ditchoom.sansio.Recorder
import com.ditchoom.sansio.RecordsRealBytes
import com.ditchoom.sansio.Replaying
import com.ditchoom.sansio.WhenFull
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

/** A recording of a session that closed while its dial was pending plays as it was: the replayed close gives the dial up too. */
class ClosedDialReplayTest {
    @Test
    fun aDialGivenUpByACloseReplaysTheSame() {
        val clock = VirtualClock()
        val recorder = Recorder(1.MiB, WhenFull.Stop)
        val transport = VirtualTransport(clock).also { it.replaying = Replaying.of(recorder, clock, BufferFactory.managed()) }
        val old = Echoes()
        val session = old.session()
        val run = session.startOn(transport)
        val seq = old.say(session, "nobody will read this")
        assertEquals(0, seq.raw)
        session.close(60.seconds, EndCode.None)
        assertTrue(run.isOver)
        val fresh = Echoes()
        val played = play(recorder.recording(), fresh)
        assertEquals(ReplayResult.Same, played.result, "$played")
        assertEquals(played.inputs, played.delivered, "$played")
        assertEquals(1, played.calls.size, "the caller is answered in the replay too")
        played.close()
        recorder.release()
    }
}
