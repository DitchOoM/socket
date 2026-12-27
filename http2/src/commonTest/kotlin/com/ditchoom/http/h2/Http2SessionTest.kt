@file:Suppress("ktlint:standard:backing-property-naming") // `val _ =` drops an answer on purpose
@file:OptIn(RecordsRealBytes::class, com.ditchoom.buffer.InternalBufferApi::class)

package com.ditchoom.http.h2

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.MiB
import com.ditchoom.buffer.managed
import com.ditchoom.http.HttpCall
import com.ditchoom.http.MessageContent
import com.ditchoom.http.Method
import com.ditchoom.http.ReceivedHead
import com.ditchoom.http.Scheme
import com.ditchoom.outcome.EndCode
import com.ditchoom.outcome.Failure
import com.ditchoom.sansio.InternalSansIoApi
import com.ditchoom.sansio.OpResult
import com.ditchoom.sansio.RealBytesOnCi
import com.ditchoom.sansio.Recorder
import com.ditchoom.sansio.RecordsRealBytes
import com.ditchoom.sansio.Replaying
import com.ditchoom.sansio.Reply
import com.ditchoom.sansio.Seq
import com.ditchoom.sansio.Session
import com.ditchoom.sansio.Settle
import com.ditchoom.sansio.WhenFull
import com.ditchoom.sansio.encode
import com.ditchoom.sansio.testkit.VirtualClock
import com.ditchoom.sansio.testkit.VirtualTransport
import com.ditchoom.sansio.testkit.recordingOf
import com.ditchoom.sansio.testkit.replayTest
import com.ditchoom.sansio.testkit.startOn
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.time.Duration.Companion.seconds

/**
 * HTTP/2 connections made with [Http2Session], the class a replay uses, and recorded as they ran: a call made before the link is
 * up, a call the app gave up on, and a link lost in the middle of a response each play back the same.
 */
class Http2SessionTest {
    private val memory = BufferFactory.managed()
    private val clock = VirtualClock()
    private val transport = VirtualTransport(clock, memory)
    private val recorder = Recorder(2.MiB, WhenFull.Stop)
    private val protocol = Http2Protocol(memory, scheme = Scheme.Http)
    private val h2 = Http2Session(H2Settings.Default, Scheme.Http, memory)
    private val session = Session(h2, Replaying.of(recorder, clock, memory))
    private val answered = ArrayList<Any>()

    /** The app's call, as the session class makes it, answering through the session. */
    private fun call(path: String): Seq {
        @OptIn(InternalSansIoApi::class)
        val reply =
            object : Reply<Any> {
                var seq = Seq(-1)

                override fun ok(value: Any): Settle {
                    answered += value
                    return session.settle(seq, OpResult(0))
                }

                override fun failed(why: Failure): Settle {
                    answered += why
                    return session.settle(seq, OpResult(0))
                }
            }
        val head = request(Method.Get, path, "host" to "example.test")
        val op = HttpCall<ReceivedHead>(Http2Protocol.SEND, head, MessageContent.None, reply, h2.client::send)
        session.reserve(op, { error("full") }, { error("ended") }) { reply.seq = it }
        val _ = session.submit(reply.seq)
        return reply.seq
    }

    private fun assertPlaysTheSame(calls: Int) {
        val file = recorder.recording().encode(memory, protocol.name, RealBytesOnCi.Allow)
        try {
            replayTest(recordingOf(file), protocol) { played ->
                played.assertSameAsRecorded()
                assertEquals(calls, played.calls.size, "$played")
            }
        } finally {
            recorder.release()
        }
    }

    @Test
    fun aCallMadeBeforeTheLinkIsUpPlaysTheSame() {
        call("/items/7")
        val run = session.startOn(transport)
        val link = transport.open()
        transport.advance(1_000)
        link.feed(buffer(serverHello))
        transport.advance(1_000)
        link.feed(buffer(headers(1, 0, status200, literal("x-note", "hello"))))
        transport.advance(500)
        link.feed(buffer(data(1, "hello", END_STREAM)))
        transport.advance(500)
        assertEquals(1, answered.size, "$answered")
        session.close(1.seconds, EndCode.None)
        link.finish()
        assertEquals(true, run.isOver)
        assertPlaysTheSame(calls = 1)
    }

    @Test
    fun aCallTheAppGaveUpOnPlaysTheSame() {
        val run = session.startOn(transport)
        val link = transport.open()
        transport.advance(1_000)
        link.feed(buffer(serverHello))
        val gone = call("/items/8")
        transport.advance(1_000)
        val _ = session.abandon(gone)
        transport.advance(1_000)
        session.close(1.seconds, EndCode.None)
        link.finish()
        assertEquals(true, run.isOver)
        assertPlaysTheSame(calls = 1)
    }

    @Test
    fun aLinkLostInTheMiddleOfAResponsePlaysTheSame() {
        call("/items/9")
        val run = session.startOn(transport)
        val link = transport.open()
        transport.advance(1_000)
        link.feed(buffer(serverHello))
        transport.advance(1_000)
        link.feed(buffer(headers(1, 0, status200, literal("x-note", "hello"))))
        transport.advance(500)
        link.finish()
        assertEquals(true, run.isOver)
        assertEquals(1, answered.size, "$answered")
        assertPlaysTheSame(calls = 1)
    }
}
