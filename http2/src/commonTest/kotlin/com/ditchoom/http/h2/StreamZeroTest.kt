package com.ditchoom.http.h2

import com.ditchoom.buffer.MiB
import com.ditchoom.http.HttpWatch
import com.ditchoom.http.MessageContent
import com.ditchoom.http.Method
import com.ditchoom.http.Status
import com.ditchoom.sansio.AllLayers
import com.ditchoom.sansio.Clock
import com.ditchoom.sansio.DrainStart
import com.ditchoom.sansio.Nanos
import com.ditchoom.sansio.Observation
import com.ditchoom.sansio.Recorder
import com.ditchoom.sansio.Watch
import com.ditchoom.sansio.WhenFull
import com.ditchoom.sansio.Where
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** Stream 0 is the connection, never a stream: a free place in the table (its id is 0) is not what [H2Stream]`(0)` names. */
class StreamZeroTest {
    private val recorder = Recorder(1.MiB, WhenFull.DropOldest)

    private val clock =
        object : Clock {
            var reads = 0L

            override fun now(): Nanos = Nanos(++reads)

            override suspend fun sleepUntil(time: Nanos) = Unit
        }

    private fun watched(): HttpWatch =
        HttpWatch.of(
            Watch.of(listOf(Observation.Kept(AllLayers.Debug, recorder)), DrainStart { error("nothing is delivered live") }, clock),
            Where.Link("h2#1"),
        )

    private fun resets(): List<H2StreamReset> =
        recorder
            .recording()
            .of(Http2)
            .map { it.fact }
            .filterIsInstance<H2StreamReset>()

    @Test
    fun cancelAndResetOfStreamZeroNameNoStreamOnAClient() {
        val rig = Rig(watch = watched())
        rig.frames()
        rig.client.cancel(H2Stream(0))
        rig.client.reset(H2Stream(0), H2Code.InternalError)
        assertEquals(emptyList(), resets(), "no stream was reset")
        // The place is as free as it was: a request opens on it.
        val (stream, _) = rig.open(request(Method.Get, "/", "host" to "h"))
        assertEquals(1, stream.id)
        assertTrue(rig.frames().any { it.type == HEADERS && it.stream == 1 })
    }

    @Test
    fun aServerAnswersNothingForStreamZero() {
        val rig = ServerRig(watch = watched())
        rig.frames()
        assertEquals(H2Answer.StreamGone, rig.server.respond(H2Stream(0), responseHead(Status.Ok), MessageContent.None))
        assertEquals(H2Answer.StreamGone, rig.server.interim(H2Stream(0), responseHead(Status.Continue)))
        rig.server.reset(H2Stream(0), H2Code.InternalError)
        assertEquals(emptyList(), resets())
        // A request that comes next is the handler's, not answered already by what was said to stream 0.
        rig.feed(get(1))
        assertEquals(listOf("request 1 GET /", "contentEnded 1 PeerFinished bytes=0"), rig.log)
        assertTrue(rig.frames().none { it.type == HEADERS || it.type == RST_STREAM }, "nothing was answered")
    }
}
