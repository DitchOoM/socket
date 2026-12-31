@file:Suppress("ktlint:standard:backing-property-naming") // `val _ =` drops an answer on purpose
@file:OptIn(RecordsRealBytes::class, com.ditchoom.buffer.InternalBufferApi::class)

package com.ditchoom.http.h1

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.MiB
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.managed
import com.ditchoom.buffer.pool.openSegmentCount
import com.ditchoom.http.AnsweredBy
import com.ditchoom.http.HeadLimits
import com.ditchoom.http.HttpCalls
import com.ditchoom.http.Method
import com.ditchoom.http.RequestHead
import com.ditchoom.http.h1.testkit.requestHead
import com.ditchoom.outcome.Failure
import com.ditchoom.sansio.CallBuilder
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
import com.ditchoom.sansio.testkit.LiveBuffers
import com.ditchoom.sansio.testkit.ReplayResult
import com.ditchoom.sansio.testkit.VirtualClock
import com.ditchoom.sansio.testkit.VirtualTransport
import com.ditchoom.sansio.testkit.recordingOf
import com.ditchoom.sansio.testkit.replayTest
import com.ditchoom.sansio.testkit.startOn
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

/**
 * A recording of a client connection on virtual time, saved to a file, read back, and played by [Http1Protocol]: the requests are
 * sent again and the connection reads what it read, one cut where it was cut. The same file played with tighter head limits
 * leaves the recording at the first read.
 */
class HttpReplayTest {
    private val memory = LiveBuffers()
    private val segments = openSegmentCount()

    /** The recording side: a connection's machine and the operation that sends a request, saying what it asked. */
    private class Rig {
        lateinit var client: H1Client
        val answered = ArrayList<String>()
        val session =
            Session(
                object : MachineFactory {
                    override fun machine(
                        session: Session,
                        link: LinkAttempt,
                    ): Machine = H1Client(H1Settings.Default, testMemory).also { client = it }

                    override fun verdict(end: Failure): Failure = end
                },
                Limits.Default.withMaxInFlightOps(1),
                Reconnect.Never,
            )

        inner class Get(
            private val head: RequestHead,
            var seq: Seq = Seq(-1),
        ) : Op() {
            override fun run(now: Nanos) {
                val _ =
                    client.send(
                        head,
                        com.ditchoom.http.MessageContent.None,
                        AnsweredBy<ReceivedResponse> {
                            answered += it
                            val _ = session.settle(seq, OpResult(0))
                        },
                    )
            }

            override fun settled(outcome: OpResult) = Unit

            override fun ended(end: Failure) = Unit

            override fun save(into: CallBuilder) = HttpCalls.describe(into, Http1Protocol.SEND, head)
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
        val get = rig.Get(requestHead(Method.Get, "/items/7", "host" to "example.test"))
        rig.session.reserve(get, { error("full") }, { error("ended") }) { place ->
            get.seq = place
            val _ = rig.session.submit(place)
        }
        transport.advance(1_000)
        link.feed("HTTP/1.1 200 OK\r\ncontent-length: 11\r\nx-note: hello\r\n\r\nhel")
        transport.advance(2_000)
        link.feed("lo world")
        transport.advance(500)
        assertEquals(listOf("200 with 2 fields, 11 content bytes, ended Failure/End/ByPeer/PeerFinished"), rig.answered)
        rig.session.close(1.seconds, com.ditchoom.outcome.EndCode.None)
        link.finish()
        assertTrue(run.isOver)
        val saved = recorder.recording().encode(memory, "http1-client/1", RealBytesOnCi.Allow)
        recorder.release()
        return saved
    }

    @Test
    fun aRecordedHttp1ConnectionPlaysFromItsFileAndAnswersTheSame() {
        val file = savedSession()
        val player = Http1Protocol(memory, heads = BufferFactory.managed())
        replayTest(recordingOf(file), player, memory) { played ->
            assertEquals(ReplayResult.Same, played.result, "$played")
            assertEquals("200 with 2 fields, 11 content bytes, ended Failure/End/ByPeer/PeerFinished", played.call(0).answer)
        }
        file.freeNativeMemory()
        memory.assertNoneLive()
        assertEquals(segments, openSegmentCount())
    }

    @Test
    fun theSameFileLeavesTheRecordingOnceTheClientReadsHeadsDifferently() {
        val file = savedSession()
        val tight = H1Settings.Default.withHeadLimits(HeadLimits.Default.withMaxHeadBytes(16.bytes))
        replayTest(recordingOf(file), Http1Protocol(memory, tight, BufferFactory.managed()), memory) { played ->
            val result = played.result
            assertIs<ReplayResult.Different>(result, "$played")
            assertTrue(result.at.raw >= 1_000, "$played")
        }
        file.freeNativeMemory()
        memory.assertNoneLive()
        assertEquals(segments, openSegmentCount())
    }
}
