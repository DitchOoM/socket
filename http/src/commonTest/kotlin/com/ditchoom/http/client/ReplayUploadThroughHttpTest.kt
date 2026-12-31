@file:Suppress("ktlint:standard:backing-property-naming") // `val _ =` drops an answer on purpose
@file:OptIn(RecordsRealBytes::class, InternalSocketApi::class, com.ditchoom.buffer.InternalBufferApi::class)

package com.ditchoom.http.client

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.managed
import com.ditchoom.http.h1.Http1Protocol
import com.ditchoom.outcome.Failure
import com.ditchoom.outcome.Outcome
import com.ditchoom.sansio.ReadBack
import com.ditchoom.sansio.RealBytesOnCi
import com.ditchoom.sansio.RecordingEdit
import com.ditchoom.sansio.RecordingFile
import com.ditchoom.sansio.RecordsRealBytes
import com.ditchoom.sansio.ScrubContents
import com.ditchoom.sansio.Secrets
import com.ditchoom.sansio.SentBytes
import com.ditchoom.sansio.UploadEnded
import com.ditchoom.sansio.UploadRefused
import com.ditchoom.sansio.UploadSent
import com.ditchoom.sansio.edit
import com.ditchoom.sansio.encode
import com.ditchoom.sansio.testkit.Conversation
import com.ditchoom.sansio.testkit.protocolReplayTest
import com.ditchoom.sansio.testkit.recordingOf
import com.ditchoom.sansio.testkit.replayTest
import com.ditchoom.transport.InternalSocketApi
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Binary uploads through the real pooled client (`HttpSettings.withReplay`), played back by [Http1Protocol]: the content the app gave
 * (every byte value) is kept as the connection took it, saved to the file, read back the same, and played the same, under a checksum of
 * what was sent and under the bytes themselves, cut at every place the peer's bytes can be cut. The pooled client hands its content to
 * the connection as one piece, so a body that does not fit the room of a flush is refused and offered again until the app gives up:
 * that call too plays back the same, as the refusals it was given.
 */
class ReplayUploadThroughHttpTest {
    private val memory = BufferFactory.managed()

    /** Every byte value, in order, repeated to [size]. */
    private fun body(size: Int): ByteArray = ByteArray(size) { (it % 256).toByte() }

    private fun bufferOf(bytes: ByteArray): PlatformBuffer {
        val buffer = memory.allocate(bytes.size.bytes)
        buffer.writeBytes(bytes, 0, bytes.size)
        buffer.resetForRead()
        return buffer
    }

    private fun protocol() = Http1Protocol(memory, heads = BufferFactory.managed())

    private class Uploaded(
        val bytes: ByteArray,
        val ends: Int,
        val refusals: Int,
    )

    private fun uploaded(facts: List<Any>): Uploaded {
        val all = BufferFactory.managed().allocate((64 * 1024).bytes)
        var ends = 0
        var refusals = 0
        for (fact in facts) {
            if (fact is UploadSent) fact.writeTo(all)
            if (fact is UploadEnded) ends++
            if (fact is UploadRefused) refusals++
        }
        all.resetForRead()
        return Uploaded(all.readByteArray(all.remaining()), ends, refusals)
    }

    /** The app's call: a POST of [content], the answer it was given kept in [answers]; runs until it waits, as the app does. */
    private class App(
        val conversation: Conversation,
        memory: BufferFactory,
        sent: SentBytes,
    ) {
        val http =
            httpForTest(
                conversation.transport,
                com.ditchoom.http.Origin
                    .Http("example.test"),
                memory,
                HttpSettings.Default.withDispatcher(Dispatchers.Unconfined).withReplay(conversation.recorder, sent),
                Pool.NoPause,
            )
        val answers = ArrayList<Outcome<String, Failure>>()
        private val scope = CoroutineScope(Dispatchers.Unconfined)

        fun post(content: PlatformBuffer): Job {
            lateinit var job: Job
            conversation.app {
                job =
                    scope.launch {
                        val ex = http.begin(Origin.POST)
                        ex.path("/up")
                        ex.body(Bodies.OctetStream, content)
                        answers += BuiltRequest(ex).read(Bodies.Text)
                    }
            }
            return job
        }
    }

    private fun recordedUpload(
        body: ByteArray,
        sent: SentBytes,
        flush: Int,
        cancel: Boolean,
        check: (Uploaded, Uploaded) -> Unit,
    ): Int =
        protocolReplayTest(protocol(), flush) {
            val app = App(this, memory, sent)
            val job = app.post(bufferOf(body))
            connect()
            peerTakes()
            if (cancel) {
                job.cancel()
                peerTakes()
            } else {
                peerSends("HTTP/1.1 200 OK\r\ncontent-length: 2\r\n\r\nok")
                assertEquals(1, app.answers.size, "${app.answers}")
            }
            val kept = uploaded(recorder.recording().all.map { it.fact })
            val file = recorder.recording().encode(memory, protocol().name, RealBytesOnCi.Allow)
            val read = assertIs<ReadBack.Replayable>(RecordingFile.read(file, memory))
            val readBack =
                uploaded(
                    read.recorder
                        .recording()
                        .all
                        .map { it.fact },
                )
            read.release()
            file.freeNativeMemory()
            check(kept, readBack)
        }

    @Test
    fun aBinaryBodyOfEveryByteValueIsKeptSavedReadBackAndPlaysTheSame() {
        val body = body(3_000)
        for (sent in listOf(SentBytes.Checksum, SentBytes.Keep)) {
            val cuts =
                recordedUpload(body, sent, flush = 4_096, cancel = false) { kept, readBack ->
                    assertContentEquals(body, kept.bytes, "the recording holds the bytes the app uploaded ($sent)")
                    assertContentEquals(kept.bytes, readBack.bytes, "the file reads back the same bytes ($sent)")
                    assertEquals(1, kept.ends)
                    assertEquals(kept.ends, readBack.ends)
                    assertEquals(kept.refusals, readBack.refusals)
                }
            assertTrue(cuts > 1, "cut at every place: $cuts")
        }
    }

    @Test
    fun aUploadTheAppCancelledWhileTheConnectionHadNoRoomForItPlaysTheSame() {
        // 5,000 bytes do not fit the 4,096 the link takes in a flush: the piece is refused at every flush until the app gives up.
        val body = body(5_000)
        for (sent in listOf(SentBytes.Checksum, SentBytes.Keep)) {
            val cuts =
                recordedUpload(body, sent, flush = 4_096, cancel = true) { kept, readBack ->
                    assertEquals(0, kept.bytes.size, "no piece was taken ($sent)")
                    assertEquals(0, kept.ends, "a cancelled upload never ends")
                    assertTrue(kept.refusals > 0, "the refusals are kept ($sent)")
                    assertEquals(kept.refusals, readBack.refusals)
                    assertEquals(0, readBack.bytes.size)
                }
            assertTrue(cuts >= 1, "played: $cuts")
        }
    }

    @Test
    fun aBodyChangedInTheFileIsNotPlayedTheSame() {
        val body = body(3_000)
        var file: PlatformBuffer? = null
        protocolReplayTest(protocol(), 4_096) {
            val app = App(this, memory, SentBytes.Keep)
            val _ = app.post(bufferOf(body))
            connect()
            peerTakes()
            peerSends("HTTP/1.1 200 OK\r\ncontent-length: 2\r\n\r\nok")
            file?.freeNativeMemory()
            file = recorder.recording().encode(memory, protocol().name, RealBytesOnCi.Allow)
        }
        replayTest(recordingOf(file!!), protocol()) { it.assertSameAsRecorded() }
        val read = assertIs<ReadBack.Replayable>(RecordingFile.read(file!!, memory))
        val edited = read.recorder.recording().edit(memory, RecordingEdit.Scrub(Secrets.None, ScrubContents.Overwrite(protocol())))
        assertTrue(edited.overwritten.inWholeBytes > 0, "the upload was overwritten")
        val changed = edited.recording.encode(memory, protocol().name, RealBytesOnCi.Allow)
        val failure = assertFailsWith<AssertionError> { replayTest(recordingOf(changed), protocol()) { it.assertSameAsRecorded() } }
        assertTrue("recorded byte" in failure.message.orEmpty(), failure.message)
        assertNull(null)
        edited.release()
        read.release()
    }
}
