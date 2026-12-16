@file:Suppress("ktlint:standard:backing-property-naming") // `val _ =` drops an answer on purpose
@file:OptIn(RecordsRealBytes::class, com.ditchoom.buffer.InternalBufferApi::class)

package com.ditchoom.http.h2

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.MiB
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.managed
import com.ditchoom.buffer.pool.openSegmentCount
import com.ditchoom.http.AnsweredBy
import com.ditchoom.http.HttpCalls
import com.ditchoom.http.Method
import com.ditchoom.http.ReceivedHead
import com.ditchoom.http.RequestContent
import com.ditchoom.http.RequestHead
import com.ditchoom.http.Scheme
import com.ditchoom.outcome.EndCode
import com.ditchoom.outcome.Failure
import com.ditchoom.sansio.CallBuilder
import com.ditchoom.sansio.Describes
import com.ditchoom.sansio.Limits
import com.ditchoom.sansio.LinkAttempt
import com.ditchoom.sansio.Machine
import com.ditchoom.sansio.MachineFactory
import com.ditchoom.sansio.Nanos
import com.ditchoom.sansio.Op
import com.ditchoom.sansio.OpResult
import com.ditchoom.sansio.RealBytesOnCi
import com.ditchoom.sansio.Reconnect
import com.ditchoom.sansio.Recorder
import com.ditchoom.sansio.RecordsRealBytes
import com.ditchoom.sansio.Replaying
import com.ditchoom.sansio.Seq
import com.ditchoom.sansio.Session
import com.ditchoom.sansio.WhenFull
import com.ditchoom.sansio.encode
import com.ditchoom.sansio.testkit.Course
import com.ditchoom.sansio.testkit.LiveBuffers
import com.ditchoom.sansio.testkit.VirtualClock
import com.ditchoom.sansio.testkit.VirtualTransport
import com.ditchoom.sansio.testkit.recordingOf
import com.ditchoom.sansio.testkit.replayTest
import com.ditchoom.sansio.testkit.startOn
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

/** A recorded HTTP/2 client connection, saved to a file and played by [Http2Replay]: the same frames, the same answer. */
class Http2ReplayTest {
    private val memory = LiveBuffers()
    private val segments = openSegmentCount()

    private class Rig {
        lateinit var client: H2Client
        val answered = ArrayList<String>()
        val session =
            Session(
                object : MachineFactory {
                    override fun machine(
                        session: Session,
                        link: LinkAttempt,
                    ): Machine = H2Client(H2Settings.Default, Scheme.Http, BufferFactory.managed()).also { client = it }

                    override fun verdict(end: Failure): Failure = end
                },
                Limits.Default,
                Reconnect.Never,
            )

        inner class Get(
            private val head: RequestHead,
            var seq: Seq = Seq(-1),
        ) : Op(),
            Describes {
            override fun run(now: Nanos) {
                val _ =
                    client.send(
                        head,
                        RequestContent.None,
                        AnsweredBy<ReceivedHead> {
                            answered += it
                            val _ = session.settle(seq, OpResult(0))
                        },
                    )
            }

            override fun settled(outcome: OpResult) = Unit

            override fun ended(end: Failure) = Unit

            override fun describe(into: CallBuilder) = HttpCalls.describe(into, Http2Replay.SEND, head)
        }
    }

    private fun savedSession(): PlatformBuffer {
        val clock = VirtualClock()
        val transport = VirtualTransport(clock, memory)
        val recorder = Recorder(2.MiB, WhenFull.Stop)
        transport.replaying = Replaying.of(recorder, clock, memory)
        val rig = Rig()
        val run = rig.session.startOn(transport)
        val link = transport.open()
        transport.advance(1_000)
        link.feed(buffer(serverHello))
        val get = rig.Get(request(Method.Get, "/items/7", "host" to "example.test"))
        rig.session.reserve(get, { error("full") }, { error("ended") }) { place ->
            get.seq = place
            val _ = rig.session.submit(place)
        }
        transport.advance(2_000)
        link.feed(buffer(headers(1, 0, status200, literal("x-note", "hello"))))
        transport.advance(500)
        link.feed(buffer(data(1, "hello", END_STREAM)))
        transport.advance(500)
        assertEquals(1, rig.answered.size, rig.answered.toString())
        assertTrue(rig.answered.single().startsWith("200 with 1 fields, 5 content bytes"), rig.answered.single())
        rig.session.close(1.seconds, EndCode.None)
        link.finish()
        assertTrue(run.isOver)
        val saved = recorder.recording().encode(memory, "http2-client/1", RealBytesOnCi.Allow)
        recorder.release()
        return saved
    }

    @Test
    fun aRecordedHttp2ConnectionPlaysFromItsFileAndAnswersTheSame() {
        val file = savedSession()
        replayTest(recordingOf(file), Http2Replay(memory, scheme = Scheme.Http, heads = BufferFactory.managed()), memory) { played ->
            assertEquals(Course.Followed, played.course, "$played")
            assertTrue("200 with 1 fields, 5 content bytes" in played.call(0).answer.toString(), "${played.call(0).answer}")
        }
        file.freeNativeMemory()
        memory.assertNoneLive()
        assertEquals(segments, openSegmentCount())
    }
}
