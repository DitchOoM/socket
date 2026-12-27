@file:Suppress("ktlint:standard:backing-property-naming") // `val _ =` drops an answer on purpose
@file:OptIn(RecordsRealBytes::class, com.ditchoom.buffer.InternalBufferApi::class)

package com.ditchoom.http.h2

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.managed
import com.ditchoom.http.HttpCall
import com.ditchoom.http.Method
import com.ditchoom.http.ReceivedHead
import com.ditchoom.http.RecordedContent
import com.ditchoom.http.Scheme
import com.ditchoom.outcome.Failure
import com.ditchoom.sansio.InternalSansIoApi
import com.ditchoom.sansio.OpResult
import com.ditchoom.sansio.Protocol
import com.ditchoom.sansio.ReadBack
import com.ditchoom.sansio.RealBytesOnCi
import com.ditchoom.sansio.RecordingEdit
import com.ditchoom.sansio.RecordingFile
import com.ditchoom.sansio.RecordsRealBytes
import com.ditchoom.sansio.Replaying
import com.ditchoom.sansio.Reply
import com.ditchoom.sansio.ScrubContents
import com.ditchoom.sansio.Secrets
import com.ditchoom.sansio.SentBytes
import com.ditchoom.sansio.Seq
import com.ditchoom.sansio.Session
import com.ditchoom.sansio.Settle
import com.ditchoom.sansio.UploadEnded
import com.ditchoom.sansio.UploadSent
import com.ditchoom.sansio.edit
import com.ditchoom.sansio.encode
import com.ditchoom.sansio.testkit.Conversation
import com.ditchoom.sansio.testkit.protocolReplayTest
import com.ditchoom.sansio.testkit.recordingOf
import com.ditchoom.sansio.testkit.replayTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertTrue

/**
 * HTTP/2 uploads through the session class a replay uses ([Http2Session] with [HttpCall]): a binary body of every byte value, in
 * several pieces and longer than one flush of the connection, is kept piece by piece, saved to the file, read back equal, and played
 * the same (under a checksum of what was sent, and under the bytes themselves) and cut at every place the peer's bytes can be cut. A
 * body changed in the file is not played the same.
 */
class Http2UploadReplayTest {
    private val memory = BufferFactory.managed()

    // 20,000 bytes: every byte value, 78 times and then some, in seven pieces. A piece goes to the connection whole, so each is smaller
    // than the 4 KiB the test link takes in one flush; the body is not.
    private val body = ByteArray(20_000) { (it % 256).toByte() }
    private val pieces = (0 until body.size step 3_000).map { body.copyOfRange(it, minOf(it + 3_000, body.size)) }

    private class App(
        val conversation: Conversation,
        val protocol: Protocol,
        sent: SentBytes,
    ) {
        val h2 = Http2Session(H2Settings.Default, Scheme.Http, BufferFactory.managed())
        val session =
            Session(h2, Replaying.of(conversation.recorder, conversation.transport.clock, BufferFactory.managed(), sent))
        val answers = ArrayList<Any>()

        fun run() = conversation.app { val _ = session.runOn(conversation.transport) }

        fun upload(content: PiecesContent): Seq {
            @OptIn(InternalSansIoApi::class)
            val reply =
                object : Reply<Any> {
                    var seq = Seq(-1)

                    override fun ok(value: Any): Settle {
                        answers += value
                        return session.settle(seq, OpResult(0))
                    }

                    override fun failed(why: Failure): Settle {
                        answers += why
                        return session.settle(seq, OpResult(0))
                    }
                }
            val recorded = RecordedContent(session, content)
            val call =
                HttpCall<ReceivedHead>(
                    Http2Protocol.SEND,
                    request(Method.Post, "/up", "host" to "example.test"),
                    recorded,
                    reply,
                    h2.client::send,
                )
            session.reserve(call, { error("full") }, { error("ended") }) {
                reply.seq = it
                recorded.placed(it)
            }
            val _ = session.submit(reply.seq)
            return reply.seq
        }
    }

    private fun protocol() = Http2Protocol(memory, scheme = Scheme.Http, heads = BufferFactory.managed())

    /** What the recording holds of the upload: its pieces in order as one run of bytes, and how many pieces and ends there are. */
    private class Uploaded(
        val bytes: ByteArray,
        val pieces: Int,
        val ends: Int,
    )

    private fun uploaded(facts: List<Any>): Uploaded {
        val all = BufferFactory.managed().allocate((64 * 1024).bytes)
        var pieces = 0
        var ends = 0
        for (fact in facts) {
            if (fact is UploadSent) {
                fact.writeTo(all)
                pieces++
            }
            if (fact is UploadEnded) ends++
        }
        all.resetForRead()
        return Uploaded(all.readByteArray(all.remaining()), pieces, ends)
    }

    private fun talk(
        conversation: Conversation,
        app: App,
        cancelAfter: Int,
    ) {
        app.run()
        conversation.connect()
        conversation.peerSends(buffer(serverHello))
        val seq = app.upload(PiecesContent(BufferFactory.managed(), pieces, cancelAfter))
        conversation.peerTakes()
        if (cancelAfter < pieces.size) {
            val _ = app.session.abandon(seq)
            conversation.peerTakes()
        } else {
            conversation.peerSends(buffer(headers(1, 0, status200)))
            conversation.peerSends(buffer(data(1, "ok", END_STREAM)))
        }
    }

    @Test
    fun aBinaryUploadInSeveralPiecesLongerThanOneFlushIsKeptSavedReadBackAndPlaysTheSame() {
        for (sent in listOf(SentBytes.Checksum, SentBytes.Keep)) {
            var kept: Uploaded? = null
            var readBack: Uploaded? = null
            val cuts =
                protocolReplayTest(protocol(), FLUSH) {
                    val app = App(this, protocol(), sent)
                    talk(this, app, cancelAfter = pieces.size)
                    assertEquals(1, app.answers.size, "${app.answers}")
                    kept = uploaded(recorder.recording().all.map { it.fact })
                    val file = recorder.recording().encode(memory, protocol().name, RealBytesOnCi.Allow)
                    val read = assertIs<ReadBack.Replayable>(RecordingFile.read(file, memory))
                    readBack =
                        uploaded(
                            read.recorder
                                .recording()
                                .all
                                .map { it.fact },
                        )
                    read.release()
                    file.freeNativeMemory()
                }
            assertTrue(cuts > 1, "cut at every place: $cuts")
            assertContentEquals(body, kept!!.bytes, "the recording holds the bytes the app uploaded ($sent)")
            assertContentEquals(kept!!.bytes, readBack!!.bytes, "the file reads back the same bytes ($sent)")
            assertEquals(1, kept!!.ends)
            assertEquals(1, readBack!!.ends)
            assertEquals(kept!!.pieces, readBack!!.pieces)
            assertTrue(kept!!.pieces >= pieces.size, "one piece at least for each the app gave: ${kept!!.pieces}")
        }
    }

    @Test
    fun anUploadTheAppCancelledAfterTheFirstPiecePlaysTheSame() {
        for (sent in listOf(SentBytes.Checksum, SentBytes.Keep)) {
            var kept: Uploaded? = null
            var readBack: Uploaded? = null
            protocolReplayTest(protocol(), FLUSH) {
                val app = App(this, protocol(), sent)
                talk(this, app, cancelAfter = 1)
                kept = uploaded(recorder.recording().all.map { it.fact })
                val file = recorder.recording().encode(memory, protocol().name, RealBytesOnCi.Allow)
                val read = assertIs<ReadBack.Replayable>(RecordingFile.read(file, memory))
                readBack =
                    uploaded(
                        read.recorder
                            .recording()
                            .all
                            .map { it.fact },
                    )
                read.release()
                file.freeNativeMemory()
            }
            assertContentEquals(pieces[0], kept!!.bytes, "only the first piece was taken ($sent)")
            assertContentEquals(kept!!.bytes, readBack!!.bytes, "the file reads back the same bytes ($sent)")
            assertEquals(0, kept!!.ends, "a cancelled upload never ends")
            assertEquals(0, readBack!!.ends)
        }
    }

    @Test
    fun aBodyChangedInTheFileIsNotPlayedTheSame() {
        var file: PlatformBuffer? = null
        protocolReplayTest(protocol(), FLUSH) {
            val app = App(this, protocol(), SentBytes.Keep)
            talk(this, app, cancelAfter = pieces.size)
            file?.freeNativeMemory()
            file = recorder.recording().encode(memory, protocol().name, RealBytesOnCi.Allow)
        }
        // The file as it was recorded plays the same; the same file with its upload overwritten does not.
        replayTest(recordingOf(file!!), protocol()) { it.assertSameAsRecorded() }
        val read = assertIs<ReadBack.Replayable>(RecordingFile.read(file!!, memory))
        val edited = read.recorder.recording().edit(memory, RecordingEdit.Scrub(Secrets.None, ScrubContents.Overwrite(protocol())))
        assertTrue(edited.overwritten.inWholeBytes > 0, "the upload was overwritten")
        val changed = edited.recording.encode(memory, protocol().name, RealBytesOnCi.Allow)
        val failure = assertFailsWith<AssertionError> { replayTest(recordingOf(changed), protocol()) { it.assertSameAsRecorded() } }
        assertTrue("recorded byte" in failure.message.orEmpty(), failure.message)
        edited.release()
        read.release()
    }

    private companion object {
        /** The bytes the test link takes in one flush: the 20,000 byte body needs seven. */
        const val FLUSH = 4_096
    }
}
