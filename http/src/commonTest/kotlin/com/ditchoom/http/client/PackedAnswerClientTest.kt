@file:OptIn(ExperimentalCoroutinesApi::class, RecordsRealBytes::class)

package com.ditchoom.http.client

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.MiB
import com.ditchoom.buffer.managed
import com.ditchoom.http.FieldList
import com.ditchoom.http.FieldNames
import com.ditchoom.http.Method
import com.ditchoom.http.RedirectRequest
import com.ditchoom.http.RequestTarget
import com.ditchoom.http.api.HttpResult
import com.ditchoom.http.client.ClientRig.Companion.PLAIN
import com.ditchoom.http.client.whole.CompressedAnswerSuite
import com.ditchoom.http.h1.Http1Protocol
import com.ditchoom.io.readEach
import com.ditchoom.outcome.End
import com.ditchoom.outcome.LossKind
import com.ditchoom.sansio.FromStart
import com.ditchoom.sansio.RealBytesOnCi
import com.ditchoom.sansio.Recorder
import com.ditchoom.sansio.RecordsRealBytes
import com.ditchoom.sansio.WhenFull
import com.ditchoom.sansio.encode
import com.ditchoom.sansio.testkit.MachineHarness
import com.ditchoom.sansio.testkit.recordingOf
import com.ditchoom.sansio.testkit.replayTest
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotSame
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

/** What of a compressed answer is the client's own, whatever the HTTP version: its silence limit, its steps, its recording, its spares. */
class PackedAnswerClientTest {
    private fun MachineHarness.answer(packed: ByteArray) {
        feed("HTTP/1.1 200 OK\r\ncontent-encoding: gzip\r\ncontent-length: ${packed.size}\r\n\r\n")
        feed(BufferFactory.managed().wrap(packed))
    }

    @Test
    fun aBlockThatIsSlowWithWhatOnePieceUnpacksToIsNoSilenceOfTheServer() =
        runTest {
            val rig = ClientRig()
            val gate = CompletableDeferred<Unit>()
            var got = 0L
            val call =
                async {
                    rig.http.send(HttpRequest.of(Method.Get, "$PLAIN/x")) {
                        body
                            .readEach {
                                got += remaining
                                skip()
                                gate.await()
                            }.let { }
                    }
                }
            runCurrent()
            val packed = CompressedAnswerSuite.zeros(8 * 1024 * 1024)
            val link = rig.link(PLAIN)
            link.feed("HTTP/1.1 200 OK\r\ncontent-encoding: gzip\r\ncontent-length: ${packed.size}\r\n\r\n")
            link.feed(BufferFactory.managed().wrap(packed.copyOf(packed.size / 2)))
            runCurrent()
            repeat(3) {
                rig.clock.advance(11.seconds.inWholeNanoseconds)
                runCurrent()
            }
            gate.complete(Unit)
            runCurrent()
            link.feed(BufferFactory.managed().wrap(packed.copyOfRange(packed.size / 2, packed.size)))
            runCurrent()
            assertIs<HttpResult.Success<*>>(call.await())
            assertEquals(8L * 1024 * 1024, got)
            rig.cut().let { }
        }

    @Test
    fun aServerThatGoesSilentAfterWhatCameWasReadIsStillNoticed() =
        runTest {
            val rig = ClientRig()
            val call = async { rig.http.send(HttpRequest.of(Method.Get, "$PLAIN/x")) { body.readEach { skip() } } }
            runCurrent()
            val packed = CompressedAnswerSuite.gzip("half of this came")
            val link = rig.link(PLAIN)
            link.feed("HTTP/1.1 200 OK\r\ncontent-encoding: gzip\r\ncontent-length: ${packed.size}\r\n\r\n")
            link.feed(BufferFactory.managed().wrap(packed.copyOf(packed.size / 2)))
            runCurrent()
            rig.clock.advance(11.seconds.inWholeNanoseconds)
            runCurrent()
            val why = assertIs<HttpResult.Incomplete>(call.await()).why
            assertEquals(LossKind.CallSilent, assertIs<End.Lost>(why).why)
            rig.cut().let { }
        }

    /** The clock stood while the block was slow with what one piece became: it runs again once that piece is read. */
    @Test
    fun aServerThatGoesSilentAfterASlowBlockCaughtUpIsStillNoticed() =
        runTest {
            val rig = ClientRig()
            val gate = CompletableDeferred<Unit>()
            val call =
                async {
                    rig.http.send(HttpRequest.of(Method.Get, "$PLAIN/x")) {
                        body
                            .readEach {
                                skip()
                                gate.await()
                            }.let { }
                    }
                }
            runCurrent()
            val packed = CompressedAnswerSuite.zeros(8 * 1024 * 1024)
            val link = rig.link(PLAIN)
            link.feed("HTTP/1.1 200 OK\r\ncontent-encoding: gzip\r\ncontent-length: ${packed.size}\r\n\r\n")
            link.feed(BufferFactory.managed().wrap(packed.copyOf(packed.size / 2)))
            runCurrent()
            rig.clock.advance(11.seconds.inWholeNanoseconds)
            runCurrent()
            assertEquals(false, call.isCompleted, "the block has what it has not read")
            gate.complete(Unit)
            runCurrent()
            rig.clock.advance(11.seconds.inWholeNanoseconds)
            runCurrent()
            val noticed = call.isCompleted
            if (!noticed) link.lose()
            runCurrent()
            assertEquals(true, noticed, "nobody watches the server any more")
            assertEquals(LossKind.CallSilent, assertIs<End.Lost>(assertIs<HttpResult.Incomplete>(call.await()).why).why)
            rig.cut().let { }
        }

    /** What a stage says of the coding is the last word: a range is of the bytes as they are. */
    @Test
    fun aStageThatAsksForARangeOrACodingGetsTheBytesAsSent() =
        runTest {
            val packed = CompressedAnswerSuite.PACKED
            for ((name, value) in listOf(FieldNames.Range to "bytes=0-99", FieldNames.AcceptEncoding to "br")) {
                val stage =
                    HopStage { request, next ->
                        val fields = FieldList(BufferFactory.managed())
                        for (i in 0 until request.fields.size) fields.addBinary(request.fields.name(i), request.fields.value(i))
                        fields.add(name, value)
                        next.send(RedirectRequest(request.method, request.url, fields, request.content))
                    }
                val rig = ClientRig { it.withStage(stage) }
                val call = async { rig.http.send(HttpRequest.of(Method.Get, "$PLAIN/x"), CompressedAnswerSuite.Size) }
                runCurrent()
                val link = rig.link(PLAIN)
                runCurrent()
                val asked = link.written().lowercase()
                if (name == FieldNames.Range) assertEquals(false, "accept-encoding" in asked, asked)
                // A coding a stage adds beside the client's own wish is the only one: the wish goes as soon as another line is there.
                if (name == FieldNames.AcceptEncoding) {
                    assertEquals(1, asked.lines().count { it.startsWith("accept-encoding") }, asked)
                    assertTrue("accept-encoding: br" in asked && "gzip" !in asked, asked)
                }
                link.answer(packed)
                assertEquals(packed.size, assertIs<HttpResult.Success<Int>>(call.await(), "$name").value, "$name")
                rig.cut().let { }
            }
            // A stage that copies the fields as they are leaves the client's own wish the client's.
            val rig =
                ClientRig {
                    it.withStage { request, next ->
                        val fields = FieldList(BufferFactory.managed())
                        for (i in 0 until request.fields.size) fields.addBinary(request.fields.name(i), request.fields.value(i))
                        next.send(RedirectRequest(request.method, request.url, fields, request.content))
                    }
                }
            val call = async { rig.http.send(HttpRequest.of(Method.Get, "$PLAIN/x"), Bodies.Text) }
            runCurrent()
            rig.link(PLAIN).answer(packed)
            assertEquals(CompressedAnswerSuite.SAID, assertIs<HttpResult.Success<String>>(call.await()).value)
            rig.cut().let { }
        }

    @Test
    fun aStepThatAsksForItselfGetsTheBytesAsSent() =
        runTest {
            val rig = ClientRig()
            val packed = CompressedAnswerSuite.gzip("raw")
            val call =
                async {
                    rig.http
                        .at(PLAIN)
                        .step { fields, _ -> fields.add(FieldNames.AcceptEncoding, "gzip") }
                        .get(RequestTarget("/x")) {
                            var bytes = 0
                            body
                                .readEach {
                                    bytes += remaining
                                    skip()
                                }.let { }
                            bytes
                        }
                }
            runCurrent()
            rig.link(PLAIN).answer(packed)
            assertEquals(packed.size, assertIs<HttpResult.Success<Int>>(call.await()).value)
            rig.cut().let { }
        }

    /** The connection's session is recorded, below the unpacking: the bytes of the wire, which play back without it. */
    @Test
    fun aRecordingHoldsThePackedBytesAndPlaysTheSame() =
        runTest {
            val memory = BufferFactory.managed()
            val recorder: Recorder<FromStart> = Recorder(8.MiB, WhenFull.Stop)
            val o = Origin(settings = { it.withReplay(recorder) })
            val text = "a text that is said again and again. ".repeat(500)
            val packed = CompressedAnswerSuite.gzip(text)
            val call = async { o.get("/a") }
            runCurrent()
            o.open().answer(packed)
            assertEquals(text, call.await().value())
            o.http.endNow()
            val file = recorder.recording().encode(memory, Http1Protocol(memory).name, RealBytesOnCi.Allow)
            try {
                assertEquals(true, file.remaining() < text.length, "${file.remaining()} bytes hold the text unpacked")
                replayTest(recordingOf(file), Http1Protocol(memory)) { played ->
                    played.assertSameAsRecorded()
                    assertEquals(1, played.calls.size)
                }
            } finally {
                recorder.release()
            }
        }

    @Test
    fun aSpareInflaterIsUsedAgainAndNoneIsKeptOnceTheClientIsOver() {
        val spares = Inflaters(BufferFactory.managed())
        val first = spares.take()
        val second = spares.take()
        assertNotSame(first, second)
        spares.giveBack(first)
        assertSame(first, spares.take())
        spares.giveBack(first)
        spares.close()
        spares.giveBack(second)
        val late = spares.take()
        assertNotSame(first, late)
        assertNotSame(second, late)
        spares.giveBack(late)
    }
}
