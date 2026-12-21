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
import com.ditchoom.http.MessageContent
import com.ditchoom.http.Method
import com.ditchoom.http.ReceivedHead
import com.ditchoom.http.RecordedContent
import com.ditchoom.http.RequestHead
import com.ditchoom.http.Scheme
import com.ditchoom.outcome.EndCode
import com.ditchoom.outcome.Failure
import com.ditchoom.sansio.Began
import com.ditchoom.sansio.BytesEncoding
import com.ditchoom.sansio.CallBuilder
import com.ditchoom.sansio.CallParts
import com.ditchoom.sansio.Connections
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
import com.ditchoom.sansio.RecordingLabel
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
import com.ditchoom.sansio.testkit.NotSearched
import com.ditchoom.sansio.testkit.Scrubbed
import com.ditchoom.sansio.testkit.Verdict
import com.ditchoom.sansio.testkit.VirtualClock
import com.ditchoom.sansio.testkit.VirtualTransport
import com.ditchoom.sansio.testkit.scrubbed
import com.ditchoom.sansio.testkit.startOn
import com.ditchoom.sansio.toReadBack
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

/**
 * A real HTTP/2 recording whose server sets a cookie in a response header, Huffman-coded as HPACK does it: the secret is not in
 * the file as plain bytes, so a search of the bytes finds nothing, and the file must not be called scrubbed.
 */
class Http2ScrubTest {
    private val memory = LiveBuffers()
    private val segments = openSegmentCount()

    // RFC 7541 C.4.2: "custom-value" Huffman-coded.
    private val secret = "custom-value"
    private val secretHuffman = bytes(0x80 or 9, 0x25, 0xa8, 0x49, 0xe9, 0x5b, 0xb8, 0xe8, 0xb4, 0xbf)

    private class Rig {
        lateinit var client: H2Client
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
                        AnsweredBy<ReceivedHead> {
                            val _ = session.settle(seq, OpResult(0))
                        },
                    )
            }

            fun placed(seq: Seq) {
                if (content is RecordedContent) content.placed(seq)
            }

            override fun settled(outcome: OpResult) = Unit

            override fun ended(end: Failure) = Unit

            override fun save(into: CallBuilder) = HttpCalls.describe(into, Http2Protocol.SEND, head, pieces.isNotEmpty())
        }
    }

    private fun savedSession(body: List<String> = emptyList()): PlatformBuffer {
        val clock = VirtualClock()
        val transport = VirtualTransport(clock, memory)
        val recorder = Recorder(2.MiB, WhenFull.Stop)
        transport.replaying = Replaying.of(recorder, clock, memory)
        val rig = Rig()
        val run = rig.session.startOn(transport)
        val link = transport.open()
        transport.advance(1_000)
        link.feed(buffer(serverHello))
        val get = rig.Get(request(if (body.isEmpty()) Method.Get else Method.Post, "/items/7", "host" to "example.test"), pieces = body)
        rig.session.reserve(get, { error("full") }, { error("ended") }) { place ->
            get.seq = place
            get.placed(place)
            val _ = rig.session.submit(place)
        }
        transport.advance(2_000)
        val setCookie = bytes(0x40, 10) + ascii("set-cookie") + secretHuffman
        link.feed(buffer(headers(1, 0, status200, setCookie)))
        transport.advance(500)
        link.feed(buffer(data(1, "hello", END_STREAM)))
        transport.advance(500)
        rig.session.close(1.seconds, EndCode.None)
        link.finish()
        assertTrue(run.isOver)
        val saved = recorder.recording().encode(memory, "http2-client/1", RealBytesOnCi.Allow)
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

    @Test
    fun aSecretTheServerSentHuffmanCodedIsNotFoundAndTheFileIsNotCalledScrubbed() {
        val file = savedSession()
        assertTrue(!contains(file, secret), "the file holds the secret only Huffman-coded")
        val read = assertIs<ReadBack.Replayable>(RecordingFile.read(file, memory))
        val answer =
            scrubbed(
                read,
                Http2Protocol(memory, scheme = Scheme.Http, heads = BufferFactory.managed()),
                Secrets.of(secret),
                memory = memory,
                check = { Verdict.Fails("always") },
            )
        val couldNot = assertIs<Scrubbed.CouldNotCheck>(answer, "$answer")
        val encoded = couldNot.places.filterIsInstance<NotSearched.Encoded>()
        assertEquals(listOf("HPACK"), encoded.map { it.by })
        read.release()
        file.freeNativeMemory()
        memory.assertNoneLive()
        assertEquals(segments, openSegmentCount())
    }

    @Test
    fun overwriteChangesTheBodyOfAnHttp2Call_whateverPartsThePlayerNames() {
        val file = savedSession(listOf("private-bo", "dy-text"))
        assertTrue(contains(file, "private-bo"), "the original holds the body")
        val read = assertIs<ReadBack.Replayable>(RecordingFile.read(file, memory))
        val player = Http2Protocol(memory, scheme = Scheme.Http, heads = BufferFactory.managed())
        val silent =
            object : Protocol(player.name) {
                override val bytesEncoding: BytesEncoding get() = player.bytesEncoding

                override fun newSession(onMessage: (Any) -> Unit): ProtocolSession = player.newSession(onMessage)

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
        val edited = read.recorder.recording().edit(memory, RecordingEdit.Scrub(Secrets.None, ScrubContents.Overwrite(player)))
        assertEquals("private-body-text".count { it != 'x' }.toLong(), edited.overwritten.inWholeBytes)
        val speaking = Connections.speaking(edited.recording, "http2-client/1")
        val back = edited.recording.toReadBack(memory, speaking, Began.Unknown, RecordingLabel.Scrubbed)
        val out = back.encode(memory)
        assertTrue(!contains(out, "private-bo") && !contains(out, "dy-text"), "the body is gone from the file")
        assertTrue(contains(out, "/items/7"), "what is not content stays")
        back.release()
        edited.release()
        read.release()
        out.freeNativeMemory()
        file.freeNativeMemory()
        memory.assertNoneLive()
        assertEquals(segments, openSegmentCount())
    }
}
