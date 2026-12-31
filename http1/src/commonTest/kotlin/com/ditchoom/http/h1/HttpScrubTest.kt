@file:Suppress("ktlint:standard:backing-property-naming") // `val _ =` drops an answer on purpose
@file:OptIn(RecordsRealBytes::class, com.ditchoom.buffer.InternalBufferApi::class)

package com.ditchoom.http.h1

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.MiB
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.managed
import com.ditchoom.buffer.pool.openSegmentCount
import com.ditchoom.http.AnsweredBy
import com.ditchoom.http.HttpCalls
import com.ditchoom.http.MessageContent
import com.ditchoom.http.Method
import com.ditchoom.http.RecordedContent
import com.ditchoom.http.RequestHead
import com.ditchoom.http.h1.testkit.requestHead
import com.ditchoom.outcome.Failure
import com.ditchoom.sansio.BytesEncoding
import com.ditchoom.sansio.CallBuilder
import com.ditchoom.sansio.CallParts
import com.ditchoom.sansio.Limits
import com.ditchoom.sansio.LinkAttempt
import com.ditchoom.sansio.Machine
import com.ditchoom.sansio.MachineFactory
import com.ditchoom.sansio.Nanos
import com.ditchoom.sansio.Op
import com.ditchoom.sansio.OpResult
import com.ditchoom.sansio.Protocol
import com.ditchoom.sansio.ProtocolSession
import com.ditchoom.sansio.ReadBack
import com.ditchoom.sansio.RealBytesOnCi
import com.ditchoom.sansio.Reconnect
import com.ditchoom.sansio.Recorder
import com.ditchoom.sansio.RecordingEdit
import com.ditchoom.sansio.RecordingFile
import com.ditchoom.sansio.RecordsRealBytes
import com.ditchoom.sansio.Replaying
import com.ditchoom.sansio.ScrubContents
import com.ditchoom.sansio.Secrets
import com.ditchoom.sansio.Seq
import com.ditchoom.sansio.Session
import com.ditchoom.sansio.WhenFull
import com.ditchoom.sansio.edit
import com.ditchoom.sansio.encode
import com.ditchoom.sansio.testkit.LiveBuffers
import com.ditchoom.sansio.testkit.Scrubbed
import com.ditchoom.sansio.testkit.Verdict
import com.ditchoom.sansio.testkit.VirtualClock
import com.ditchoom.sansio.testkit.VirtualTransport
import com.ditchoom.sansio.testkit.scrubbed
import com.ditchoom.sansio.testkit.startOn
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

/** HTTP/1 recordings scrubbed: the body of a call is overwritten when asked, and the secrets the server sent are found (nothing here is encoded). */
class HttpScrubTest {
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
            private val pieces: List<String> = emptyList(),
        ) : Op() {
            private val content =
                if (pieces.isEmpty()) {
                    MessageContent.None
                } else {
                    RecordedContent(
                        session,
                        PiecesContent(
                            BufferFactory.managed(),
                            pieces.map {
                                it.encodeToByteArray()
                            },
                        ),
                    )
                }

            override fun run(now: Nanos) {
                val _ =
                    client.send(
                        head,
                        content,
                        AnsweredBy<ReceivedResponse> {
                            answered += it
                            val _ = session.settle(seq, OpResult(0))
                        },
                    )
            }

            fun placed(seq: Seq) {
                if (content is RecordedContent) content.placed(seq)
            }

            override fun settled(outcome: OpResult) = Unit

            override fun ended(end: Failure) = Unit

            override fun save(into: CallBuilder) = HttpCalls.describe(into, Http1Protocol.SEND, head, pieces.isNotEmpty())
        }
    }

    private fun savedSession(body: List<String>): PlatformBuffer {
        val clock = VirtualClock()
        val transport = VirtualTransport(clock, memory)
        val recorder = Recorder(2.MiB, WhenFull.Stop)
        transport.replaying = Replaying.of(recorder, clock, memory)
        val rig = Rig()
        val run = rig.session.startOn(transport)
        val link = transport.open()
        val post = rig.Get(requestHead(Method.Post, "/items/7", "host" to "example.test", "transfer-encoding" to "chunked"), pieces = body)
        rig.session.reserve(post, { error("full") }, { error("ended") }) { place ->
            post.seq = place
            post.placed(place)
            val _ = rig.session.submit(place)
        }
        transport.advance(1_000)
        link.feed("HTTP/1.1 200 OK\r\ncontent-length: 2\r\nset-cookie: sid=9f8e7d6c\r\n\r\nok")
        transport.advance(500)
        rig.session.close(1.seconds, com.ditchoom.outcome.EndCode.None)
        link.finish()
        assertTrue(run.isOver)
        val saved = recorder.recording().encode(memory, "http1-client/1", RealBytesOnCi.Allow)
        recorder.release()
        return saved
    }

    private fun contains(
        file: PlatformBuffer,
        text: String,
    ): Boolean {
        for (i in 0..file.limit() - text.length) {
            var same = true
            for (j in text.indices) {
                if (file[i + j] != text[j].code.toByte()) {
                    same = false
                    break
                }
            }
            if (same) return true
        }
        return false
    }

    private fun player() = Http1Protocol(memory, heads = BufferFactory.managed())

    @Test
    fun overwriteChangesTheBodyOfAnHttp1Call_whateverPartsThePlayerNames() {
        val file = savedSession(listOf("private-bo", "dy-text"))
        assertTrue(contains(file, "private-bo"), "the original holds the body")
        val read = assertIs<ReadBack.Replayable>(RecordingFile.read(file, memory))
        val inner = player()
        val silent =
            object : Protocol(inner.name) {
                override val bytesEncoding: BytesEncoding get() = inner.bytesEncoding

                override fun newSession(onMessage: (Any) -> Unit): ProtocolSession = inner.newSession(onMessage)

                override fun contentParts(call: CallParts): IntRange = IntRange.EMPTY
            }
        val before = read.recorder.recording().edit(memory, RecordingEdit.Scrub(Secrets.None, ScrubContents.Overwrite(silent)))
        assertEquals(
            "private-body-text"
                .count {
                    it != 'x'
                }.toLong(),
            before.overwritten.inWholeBytes,
            "what a call uploads is content whatever parts the player names",
        )
        before.release()
        val done =
            assertIs<Scrubbed.Done<String>>(
                scrubbed(read, player(), Secrets.of("sid=9f8e7d6c"), ScrubContents.Overwrite(player()), memory) { Verdict.Fails("always") },
            )
        assertEquals(("private-body-text".count { it != 'x' } + "sid=9f8e7d6c".length).toLong(), done.overwritten.inWholeBytes)
        val out = done.recording.encode(memory)
        assertTrue(!contains(out, "private-bo") && !contains(out, "dy-text"), "the body is gone from the file")
        assertTrue(!contains(out, "sid=9f8e7d6c"), "the cookie the server sent is gone from the file")
        assertTrue(contains(out, "/items/7"), "what is not content stays")
        done.recording.release()
        read.release()
        out.freeNativeMemory()
        file.freeNativeMemory()
        memory.assertNoneLive()
        assertEquals(segments, openSegmentCount())
    }
}
