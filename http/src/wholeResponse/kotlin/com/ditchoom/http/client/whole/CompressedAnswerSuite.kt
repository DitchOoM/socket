@file:OptIn(ExperimentalCoroutinesApi::class, ExperimentalHttpApi::class, ExperimentalAtomicApi::class, InternalBufferApi::class)

package com.ditchoom.http.client.whole

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.BufferWrapper
import com.ditchoom.buffer.ByteCount
import com.ditchoom.buffer.ByteOrder
import com.ditchoom.buffer.InternalBufferApi
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.compression.CompressionAlgorithm
import com.ditchoom.buffer.compression.CompressionException
import com.ditchoom.buffer.compression.StreamingCompressor
import com.ditchoom.buffer.compression.create
import com.ditchoom.buffer.managed
import com.ditchoom.buffer.pool.ByteSegments
import com.ditchoom.buffer.readText
import com.ditchoom.http.ExperimentalHttpApi
import com.ditchoom.http.FieldNames
import com.ditchoom.http.Method
import com.ditchoom.http.ResponseTooLarge
import com.ditchoom.http.Trailers
import com.ditchoom.http.Undecodable
import com.ditchoom.http.api.HttpResult
import com.ditchoom.http.client.Bodies
import com.ditchoom.http.client.BodyDecoder
import com.ditchoom.http.client.HttpClient
import com.ditchoom.http.client.HttpRequest
import com.ditchoom.http.client.HttpResponse
import com.ditchoom.http.client.HttpSettings
import com.ditchoom.http.client.get
import com.ditchoom.http.client.head
import com.ditchoom.http.client.send
import com.ditchoom.http.count
import com.ditchoom.io.read
import com.ditchoom.io.readEach
import com.ditchoom.outcome.End
import com.ditchoom.outcome.LossCause
import com.ditchoom.outcome.LossKind
import com.ditchoom.outcome.OriginalSize
import com.ditchoom.sansio.Fields
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestResult
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlin.concurrent.atomics.AtomicInt
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.concurrent.atomics.fetchAndIncrement
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

/** The server of one HTTP version under a client, everything on the test's thread and clock: the newest request is the one it answers. */
interface AnswerRig {
    val http: HttpClient

    /** An address of the server; every path is answered by the test. */
    val url: String

    /** The fields of the request that came last, once it came: lower-case name and value. */
    fun asked(): List<Pair<String, String>>

    /** The final head of the answer; [length] is said as `Content-Length` when it is given (HTTP/1.1 sends chunks otherwise). */
    fun head(
        status: Int = 200,
        fields: List<Pair<String, String>> = emptyList(),
        length: Int = UNSAID,
        isLast: Boolean = false,
    )

    /** The next bytes of the content, as one frame or chunk. */
    fun piece(bytes: ByteArray)

    /** The content is whole. */
    fun end(trailers: List<Pair<String, String>> = emptyList())

    /** The server breaks the answer off. */
    fun cut()

    /** [end] is what [cut] is to be told as in this version. */
    fun assertCut(end: End)

    companion object {
        const val UNSAID = -1
    }
}

/** Counts what a client takes of its memory. */
class CountedAnswers(
    private val inner: BufferFactory = BufferFactory.managed(),
) : BufferFactory by inner {
    private val made = AtomicInt(0)
    private val freed = AtomicInt(0)
    private val twice = AtomicInt(0)
    val out: Int get() = made.load() - freed.load()

    fun assertAllBack(where: String) {
        assertEquals(0, out, "$where: buffers not given back")
        assertEquals(0, twice.load(), "$where: buffers given back twice")
    }

    override fun allocate(
        size: ByteCount,
        byteOrder: ByteOrder,
    ): PlatformBuffer {
        made.fetchAndIncrement().let { }
        return Counted(inner.allocate(size, byteOrder))
    }

    private inner class Counted(
        private val buffer: PlatformBuffer,
    ) : PlatformBuffer by buffer,
        BufferWrapper {
        private val gone = AtomicInt(0)

        override fun wrapped(): PlatformBuffer = buffer

        override fun freeNativeMemory() {
            if (gone.fetchAndIncrement() > 0) return twice.fetchAndIncrement().let { }
            freed.fetchAndIncrement().let { }
            buffer.freeNativeMemory()
        }
    }
}

/**
 * Compressed answers, the same rows for every HTTP version: the client asks for gzip and its caller reads what the server meant, unless the
 * application asked for itself. Implemented once per version, over its [AnswerRig].
 */
abstract class CompressedAnswerSuite {
    /** Runs [script] against a client of [memory] with [settings], then ends the client. */
    protected abstract fun served(
        memory: CountedAnswers,
        settings: (HttpSettings) -> HttpSettings,
        script: suspend Served.() -> Unit,
    ): TestResult

    private fun rows(
        settings: (HttpSettings) -> HttpSettings = { it },
        script: suspend Served.() -> Unit,
    ): TestResult = served(CountedAnswers(), settings, script)

    /** One client and its server; a call and its answer at a time. */
    class Served(
        val test: TestScope,
        val rig: AnswerRig,
        val memory: CountedAnswers,
    ) {
        val http: HttpClient get() = rig.http
        val request: HttpRequest = HttpRequest.of(Method.Get, rig.url)

        fun <T> begin(call: suspend () -> T): Deferred<T> = test.async { call() }.also { test.runCurrent() }

        fun gzipHead(
            status: Int = 200,
            length: Int = AnswerRig.UNSAID,
        ) = rig.head(status, listOf("content-encoding" to "gzip", "x-kept" to "yes"), length).also { test.runCurrent() }

        fun piece(bytes: ByteArray) {
            if (bytes.isEmpty()) return
            rig.piece(bytes)
            test.runCurrent()
        }

        fun end(trailers: List<Pair<String, String>> = emptyList()) {
            rig.end(trailers)
            test.runCurrent()
        }

        /** Runs [call] and answers it: 200, gzip, [pieces], the end. */
        suspend fun <T> answered(
            vararg pieces: ByteArray,
            call: suspend () -> T,
        ): T {
            val under = begin(call)
            gzipHead()
            for (bytes in pieces) piece(bytes)
            end()
            return under.await()
        }

        suspend fun whole(vararg pieces: ByteArray): HttpResult<String> = answered(*pieces) { http.send(request, Bodies.Text) }

        suspend fun byBlock(vararg pieces: ByteArray): HttpResult<String> = answered(*pieces) { http.send(request) { text() } }
    }

    // ── what is asked ────────────────────────────────────────────────────────────────────────────────────────────

    @Test
    fun theClientAsksForGzipItself() =
        rows {
            val call = begin { http.send(request, Bodies.Text) }
            assertEquals(listOf("gzip"), rig.asked().filter { it.first == "accept-encoding" }.map { it.second })
            gzipHead()
            piece(PACKED)
            end()
            assertEquals(SAID, call.await().value())
        }

    @Test
    fun anApplicationThatAsksForItselfGetsTheBytesAndTheHeadAsSent() =
        rows {
            for (own in listOf("gzip", "br, gzip", "identity")) {
                val seen = ArrayList<String>()
                val call =
                    begin {
                        http.send(request.withField(FieldNames.AcceptEncoding, own)) {
                            seen += head.fields.names()
                            bytes()
                        }
                    }
                assertEquals(listOf(own), rig.asked().filter { it.first == "accept-encoding" }.map { it.second })
                gzipHead(length = PACKED.size)
                piece(PACKED)
                end()
                assertEquals(PACKED.toList(), call.await().value(), own)
                assertTrue("content-encoding" in seen && "content-length" in seen, "$own: $seen")
            }
        }

    @Test
    fun aRangeIsOfTheBytesAsTheyAreAndAsksForNoCompression() =
        rows {
            val call = begin { http.send(request.withField(FieldNames.Range, "bytes=0-9")) { bytes() } }
            assertEquals(emptyList(), rig.asked().filter { it.first == "accept-encoding" })
            gzipHead(status = 206)
            piece(PACKED)
            end()
            assertEquals(PACKED.toList(), call.await().value())
        }

    // ── what is unpacked ─────────────────────────────────────────────────────────────────────────────────────────

    @Test
    fun theHeadDescribesTheUnpackedContent() =
        rows {
            val call =
                begin {
                    http.send(request) {
                        val names = head.fields.names()
                        names to text()
                    }
                }
            gzipHead(length = PACKED.size)
            piece(PACKED)
            end()
            val (names, text) = call.await().value()
            assertEquals(SAID, text)
            assertTrue("x-kept" in names, "$names")
            assertTrue("content-encoding" !in names && "content-length" !in names, "$names")
        }

    @Test
    fun aGzipStreamCutIntoTwoReadsAnywhereIsOneContent() =
        rows {
            for (at in 1 until PACKED.size) {
                val (a, b) = PACKED.copyOfRange(0, at) to PACKED.copyOfRange(at, PACKED.size)
                assertEquals(SAID, whole(a, b).value(), "whole, cut at $at")
                assertEquals(SAID, byBlock(a, b).value(), "by a block, cut at $at")
            }
            val single = PACKED.map { byteArrayOf(it) }.toTypedArray()
            assertEquals(SAID, whole(*single).value(), "whole, byte by byte")
            assertEquals(SAID, byBlock(*single).value(), "by a block, byte by byte")
        }

    @Test
    fun severalMembersAreOneContent() =
        rows {
            assertEquals(SAID + SAID, whole(PACKED + PACKED).value())
            assertEquals(SAID + SAID, byBlock(PACKED, PACKED).value())
        }

    @Test
    fun aLargeContentComesBackAsItWas() =
        rows {
            val text = buildString { repeat(20_000) { append("line ").append(it * 7919L % 10_007).append('\n') } }
            val packed = gzip(text)
            val pieces = packed.toList().chunked(5_000) { it.toByteArray() }.toTypedArray()
            assertTrue(packed.size > 20_000, "${packed.size} bytes are too few to say much")
            assertEquals(text, whole(*pieces).value())
            assertEquals(text, byBlock(*pieces).value())
        }

    @Test
    fun aContentOfNoBytesIsEmptyWhateverItsHeadSays() =
        rows {
            assertEquals("", whole().value())
            assertEquals("", byBlock().value())
        }

    @Test
    fun aCodingTheClientDidNotAskForIsLeftAlone() =
        rows {
            val untouched =
                listOf(
                    listOf("content-encoding" to "br"),
                    listOf("content-encoding" to "gzip, gzip"),
                    listOf("content-encoding" to "br, gzip"),
                    listOf("content-encoding" to "gzip", "content-encoding" to "gzip"),
                    listOf("content-encoding" to "gzipped"),
                    emptyList(),
                )
            for (fields in untouched) {
                val call = begin { http.send(request) { head.fields.count(FieldNames.ContentEncoding) to bytes() } }
                rig.head(200, fields)
                test.runCurrent()
                piece(PACKED)
                end()
                assertEquals(fields.size to PACKED.toList(), call.await().value(), "$fields")
            }
            for (name in listOf("GZip", "x-gzip")) {
                val call = begin { http.send(request, Bodies.Text) }
                rig.head(200, listOf("content-encoding" to name))
                test.runCurrent()
                piece(PACKED)
                end()
                assertEquals(SAID, call.await().value(), name)
            }
        }

    @Test
    fun anAnswerWithoutContentKeepsItsHead() =
        rows {
            val asked = begin { http.head(rig.url) { head.fields.names() } }
            rig.head(200, listOf("content-encoding" to "gzip"), length = PACKED.size, isLast = true)
            test.runCurrent()
            assertTrue(asked.await().value().containsAll(listOf("content-encoding", "content-length")))
            val none = begin { http.send(request) { head.fields.names() } }
            rig.head(204, listOf("content-encoding" to "gzip"), isLast = true)
            test.runCurrent()
            assertTrue("content-encoding" in none.await().value())
            val current = begin { http.send(request, Bodies.Text) }
            rig.head(304, listOf("content-encoding" to "gzip"), isLast = true)
            test.runCurrent()
            val same = assertIs<HttpResult.Redirection.NotModified>(current.await())
            assertTrue("content-encoding" in same.head.fields.names())
        }

    @Test
    fun theTextOfARefusalIsUnpackedAndADamagedOneStillSaysItsStatus() =
        rows {
            val refused = begin { http.send(request, Bodies.Text) }
            gzipHead(status = 404)
            piece(PACKED)
            end()
            val no = assertIs<HttpResult.ClientError.NotFound>(refused.await())
            assertEquals(SAID, no.content.decodeToString())
            assertEquals(OriginalSize.Exactly(SAID.length.toLong()), no.content.originalSize)
            assertTrue("content-encoding" !in no.head.fields.names())
            val damaged = begin { http.send(request, Bodies.Text) }
            gzipHead(status = 500)
            piece(PACKED.copyOfRange(0, PACKED.size - 3))
            end()
            val error = assertIs<HttpResult.ServerError.InternalServerError>(damaged.await())
            assertEquals(SAID, error.content.decodeToString())
            assertIs<OriginalSize.AtLeast>(error.content.originalSize)
        }

    @Test
    fun eachHopOfARedirectAsksAndTheLastAnswerIsUnpacked() =
        rows {
            val call = begin { http.send(request, Bodies.Text) }
            rig.head(302, listOf("location" to "/next", "content-encoding" to "gzip"))
            test.runCurrent()
            piece(PACKED)
            end()
            assertEquals(listOf("gzip"), rig.asked().filter { it.first == "accept-encoding" }.map { it.second })
            gzipHead()
            piece(PACKED)
            end()
            assertEquals(SAID, call.await().value())
        }

    // ── what is broken ───────────────────────────────────────────────────────────────────────────────────────────

    /** A content that is no whole gzip stream: read whole it is unreadable, and a block's reads end with why. */
    private suspend fun Served.assertDamaged(
        bytes: ByteArray,
        where: String,
    ) {
        val whole = assertIs<HttpResult.Unreadable>(whole(bytes), where)
        assertIs<CompressionException>(assertIs<Undecodable.Corrupt>(whole.why, where).cause, where)
        var end: End = End.WeFinished
        val got = StringBuilder()
        val block =
            answered(bytes) {
                http.send(request) {
                    end = body.readEach { got.append(readString()) }
                    assertEquals(end, body.readEach { }, "$where: every later read says the same")
                }
            }
        val cut = assertIs<HttpResult.Incomplete>(block, where)
        assertEquals(end, cut.why, where)
        val lost = assertIs<End.Lost>(end, where)
        assertEquals(LossKind.MessageBoundary, lost.why, where)
        assertIs<Undecodable.Corrupt>(assertIs<LossCause.Failed>(lost.cause, where).failure, where)
        assertTrue((SAID + SAID).startsWith(got.toString()), "$where: $got")
        assertEquals(got.length.toLong(), cut.received.inWholeBytes, where)
    }

    @Test
    fun aGzipStreamThatEndsTooEarlyIsNeverASuccessWhereverItEnds() =
        rows { for (at in 1 until PACKED.size) assertDamaged(PACKED.copyOfRange(0, at), "ends at $at") }

    @Test
    fun aWrongChecksumOrLengthOrMagicIsNoSuccess() =
        rows {
            for (at in listOf(0, 1, 2) + (PACKED.size - 8 until PACKED.size)) {
                val flipped = PACKED.copyOf().also { it[at] = (it[at].toInt() xor 0x10).toByte() }
                assertDamaged(flipped, "byte $at flipped")
            }
            assertDamaged(SAID.encodeToByteArray(), "not packed at all")
        }

    @Test
    fun bytesAfterTheEndAreNoPartOfAContent() =
        rows {
            assertDamaged(PACKED + byteArrayOf(0), "a zero")
            assertDamaged(PACKED + ByteArray(512), "a block of zeros")
            assertDamaged(PACKED + "more".encodeToByteArray(), "text")
            assertDamaged(PACKED + PACKED.copyOfRange(0, 12), "half a member")
        }

    @Test
    fun aConnectionThatBreaksIsToldAsThatAndNotAsDamage() =
        rows {
            val block = begin { http.send(request) { text() } }
            gzipHead()
            piece(flushed("half of it").single())
            rig.cut()
            test.runCurrent()
            val cut = assertIs<HttpResult.Incomplete>(block.await())
            rig.assertCut(cut.why)
            assertEquals("half of it".length.toLong(), cut.received.inWholeBytes, "what was read of it, unpacked")
        }

    @Test
    fun aContentPastTheBoundWhoseConnectionThenBreaksIsTooLarge(): TestResult =
        rows({ it.withMaxContentBytes(1000.bytes) }) {
            for (isCut in listOf(false, true)) {
                val call = begin { http.send(request, Bodies.Text) }
                gzipHead()
                piece(flushed("0123456789".repeat(200)).single())
                if (isCut) rig.cut() else piece(lastOf("0123456789".repeat(200)))
                if (!isCut) end()
                test.runCurrent()
                val more = assertIs<HttpResult.Unreadable>(call.await(), "cut: $isCut")
                assertEquals(1000.bytes, assertIs<ResponseTooLarge>(more.why).allowed)
            }
            val short = begin { http.send(request, Bodies.Text) }
            gzipHead()
            piece(flushed("0123456789").single())
            rig.cut()
            test.runCurrent()
            rig.assertCut(assertIs<HttpResult.Incomplete>(short.await(), "the call after them").why)
        }

    /** A content nobody wants is not unpacked: nothing is looked at, so nothing is found damaged; the bound stays. */
    @Test
    fun aContentThatIsDiscardedIsNotUnpacked(): TestResult =
        rows({ it.withMaxContentBytes(4096.bytes) }) {
            assertIs<HttpResult.Success<Unit>>(answered(PACKED) { http.send(request, Bodies.Discard) })
            assertIs<HttpResult.Success<Unit>>(answered(PACKED.copyOf(20)) { http.send(request, Bodies.Discard) })
            assertIs<HttpResult.Success<Unit>>(answered(zeros(1 shl 20)) { http.send(request, Bodies.Discard) })
            val large = gzip(Random(1).nextBytes(5000), 1)
            assertIs<ResponseTooLarge>(assertIs<HttpResult.Unreadable>(answered(large) { http.send(request, Bodies.Discard) }).why)
            // With Discard the limit counts the packed bytes: nothing is unpacked to find that they are as many as it allows after all.
            val same = gzip(Random(2).nextBytes(4096), 1)
            assertTrue(same.size > 4096, "${same.size}")
            assertIs<ResponseTooLarge>(assertIs<HttpResult.Unreadable>(answered(same) { http.send(request, Bodies.Discard) }).why)
            val refused = begin { http.send(request, Bodies.Discard) }
            gzipHead(status = 404)
            piece(PACKED)
            end()
            assertEquals(SAID, assertIs<HttpResult.ClientError.NotFound>(refused.await()).content.decodeToString())
        }

    // ── how much and when ────────────────────────────────────────────────────────────────────────────────────────

    @Test
    fun theBoundIsOfUnpackedBytes(): TestResult {
        val text = "0123456789abcdef".repeat(4096)
        val packed = gzip(text)
        return rows({ it.withMaxContentBytes(text.length.bytes) }) {
            assertEquals(text, whole(packed).value(), "just as much as is allowed")
            val more = assertIs<HttpResult.Unreadable>(whole(gzip(text + "x")))
            assertEquals(text.length.bytes, assertIs<ResponseTooLarge>(more.why).allowed)
            assertTrue(text.startsWith(more.content.decodeToString()))
            // What does not shrink is a little larger packed: it is still as much as is allowed.
            val same = gzip(Random(1).nextBytes(text.length), 1)
            assertTrue(same.size > text.length, "${same.size}")
            assertEquals(text.length, answered(same) { http.send(request, Size) }.value())
        }
    }

    @Test
    fun aSmallContentThatUnpacksToAHugeOneStopsAtTheBoundAndIsAheadOfABlockByOneStep(): TestResult {
        val bomb = zeros(BOMB)
        assertTrue(bomb.size < BOMB / 900, "${bomb.size} bytes")
        return rows({ it.withMaxContentBytes((1 shl 20).bytes) }) {
            assertIs<ResponseTooLarge>(assertIs<HttpResult.Unreadable>(whole(bomb)).why)
            val idle = memory.out
            var most = 0
            var got = 0L
            val read =
                answered(bomb) {
                    http.send(request) {
                        body
                            .readEach {
                                most = maxOf(most, memory.out - idle)
                                got += remaining
                                skip()
                            }.let { }
                    }
                }
            assertIs<HttpResult.Success<Unit>>(read)
            assertEquals(BOMB.toLong(), got)
            // A step of 1 KiB becomes at most 1032 KiB, in chunks of 4 KiB; the few more are the connection's.
            assertTrue(most <= 1032 / 4 + 8, "$most buffers ahead of the block")
        }
    }

    /** The server never ends it: the packed bytes themselves are bounded, not only what they become. */
    @Test
    fun aContentOfPackedNothingReadWholeStopsAtTheBound(): TestResult =
        rows({ it.withMaxContentBytes((1 shl 16).bytes) }) {
            val call = begin { http.send(request, Bodies.Text) }
            gzipHead()
            piece(GZIP_HEAD)
            repeat(8) { piece(nothing(10_000)) }
            val got = call.isCompleted
            rig.cut()
            test.runCurrent()
            assertTrue(got, "80,000 packed bytes, and it still waits for more")
            assertIs<ResponseTooLarge>(assertIs<HttpResult.Unreadable>(call.await()).why)
        }

    /**
     * The answer is said whole with [pieces], and a coroutine queued behind the call's own resumption cancels it: true when that coroutine had
     * its turn before [call] was over, as it must between two stretches of a bounded amount of packed and of unpacked bytes.
     */
    private suspend fun Served.cancelledBehind(
        vararg pieces: ByteArray,
        call: suspend () -> Unit,
    ): Boolean {
        val under = begin { call() }
        gzipHead()
        for (bytes in pieces) rig.piece(bytes)
        rig.end()
        test.launch { under.cancel() }
        test.runCurrent()
        return under.isCancelled
    }

    @Test
    fun aBombReadByABlockCanBeCancelled() =
        rows {
            val bomb = zeros(BOMB)
            assertTrue(
                cancelledBehind(bomb) { http.send(request) { body.readEach { skip() }.let { } }.let { } },
                "16 MiB of output in one go",
            )
        }

    @Test
    fun aBombReadWholeCanBeCancelled() =
        rows({ it.withMaxContentBytes((64 shl 20).bytes) }) {
            val bomb = zeros(BOMB)
            assertTrue(cancelledBehind(bomb) { http.send(request, Size).let { } }, "16 MiB of output in one go")
        }

    @Test
    fun packedNothingReadWholeCanBeCancelled() =
        rows({ it.withMaxContentBytes((64 shl 20).bytes) }) {
            assertTrue(
                cancelledBehind(
                    GZIP_HEAD,
                    *Array(128) {
                        nothing(65_535)
                    },
                ) { http.send(request, Size).let { } },
                "8 MiB of packed nothing in one go",
            )
        }

    @Test
    fun whatTheServerFlushedIsReadBeforeTheNextOfItComes() =
        rows {
            val events = listOf("data: one\n\n", "data: two\n\n", "data: three\n\n")
            val seen = ArrayList<String>()
            val call = begin { http.send(request) { body.readEach { seen += readString() } } }
            gzipHead()
            for ((i, bytes) in flushed(*events.toTypedArray()).withIndex()) {
                piece(bytes)
                assertEquals(events.take(i + 1).joinToString(""), seen.joinToString(""), "after event $i")
            }
            piece(lastOf(events.joinToString("")))
            end()
            assertEquals(End.PeerFinished, call.await().value())
        }

    @Test
    fun aBlockThatLeavesInTheMiddleHoldsNothing() =
        rows {
            val packed = gzip("abcdefgh".repeat(50_000))

            class Boom : RuntimeException()
            val before = memory.out
            val early = begin { http.send(request) { body.read { readByte() }.let { "left" } } }
            gzipHead()
            piece(packed)
            assertEquals("left", early.await().value())
            test.runCurrent()
            val threw = begin { runCatching { http.send(request) { body.readEach { throw Boom() }.let { } } } }
            gzipHead()
            piece(packed.copyOfRange(0, packed.size / 2))
            assertIs<Boom>(threw.await().exceptionOrNull())
            val cancelled = begin { http.send(request) { body.readEach { awaitCancellation() }.let { } } }
            gzipHead()
            piece(packed)
            cancelled.cancel()
            test.runCurrent()
            assertEquals(SAID, whole(PACKED).value(), "a call after them")
            test.runCurrent()
            assertTrue(memory.out - before <= STANDING, "${memory.out - before} buffers more than before")
        }

    @Test
    fun aKeptPieceOutlivesTheBlockAndIsGivenBackOnce() =
        rows {
            val kept = ArrayList<ByteSegments>()
            assertIs<HttpResult.Success<*>>(answered(PACKED) { http.send(request) { body.readEach { kept += retain() }.let { } } })
            assertEquals(SAID, whole(PACKED).value())
            val text = StringBuilder()
            for (piece in kept) {
                piece.forEachRun { text.append(it.readText(it.remaining())) }
                piece.close()
            }
            assertEquals(SAID, text.toString())
        }

    @Test
    fun trailersAreReadableAfterTheEndOfTheUnpackedContent() =
        rows {
            var early: Trailers = Trailers.None
            val call =
                begin {
                    http.send(request) {
                        early = trailers()
                        text() to assertIs<Trailers.Received>(trailers()).fields.names()
                    }
                }
            gzipHead()
            piece(PACKED)
            end(listOf("x-sum" to "42"))
            assertEquals(SAID to listOf("x-sum"), call.await().value())
            assertEquals(Trailers.NotReached, early)
        }

    companion object {
        const val SAID = "one two three, one two three, one two three; four."

        /** [SAID] as `gzip` wrote it, with a file name and a time in its header. */
        val PACKED =
            "1f8b08080100000002ff612e74787400cbcf4b552829cf5728c9284a4dd551c8c7c3b55648cb2f2dd20300ec53a6c732000000".hexToByteArray()

        const val BOMB = 16 * 1024 * 1024

        /** What an exchange and its connection keep between calls, and a call that was left takes its own with it for a while. */
        const val STANDING = 8

        fun <T> HttpResult<T>.value(): T = assertIs<HttpResult.Success<T>>(this, "$this").value

        suspend fun HttpResponse.text(): String =
            StringBuilder().also { all -> body.readEach { all.append(readString()) }.let { } }.toString()

        suspend fun HttpResponse.bytes(): List<Byte> =
            ArrayList<Byte>().also { all -> body.readEach { while (remaining > 0) all += readByte() }.let { } }

        fun Fields.names(): List<String> = (0 until size).map { name(it).text.lowercase() }

        /** Reads how many bytes a content is. */
        val Size = BodyDecoder { content, _ -> content.remaining() }

        private fun buffer(bytes: ByteArray): ReadBuffer =
            BufferFactory.managed().allocate(maxOf(1, bytes.size).bytes).also {
                it.writeBytes(bytes, 0, bytes.size)
                it.resetForRead()
            }

        private class Out {
            private val parts = ArrayList<ByteArray>()
            val add: (ReadBuffer) -> Unit = { parts += it.readByteArray(it.remaining()) }

            fun take(): ByteArray {
                val all = ByteArray(parts.sumOf { it.size })
                var at = 0
                for (part in parts) {
                    part.copyInto(all, at)
                    at += part.size
                }
                parts.clear()
                return all
            }
        }

        /** The head of a gzip member. */
        val GZIP_HEAD: ByteArray = PACKED.copyOf(10).also { it[3] = 0 }

        /** [size] bytes of deflate's empty blocks: valid, and nothing. */
        fun nothing(size: Int): ByteArray = ByteArray(size) { if (it % 5 < 3) 0 else -1 }

        private fun compressor() = StreamingCompressor.create(CompressionAlgorithm.Gzip, bufferFactory = BufferFactory.managed())

        fun gzip(text: String): ByteArray = gzip(text.encodeToByteArray(), 1)

        fun zeros(size: Int): ByteArray = gzip(ByteArray(1 shl 16), size shr 16)

        fun gzip(
            bytes: ByteArray,
            times: Int,
        ): ByteArray {
            val out = Out()
            val gzip = compressor()
            repeat(times) { gzip.compress(buffer(bytes), out.add) }
            gzip.finish(out.add)
            gzip.close()
            return out.take()
        }

        /** The packed bytes of each of [events] as a server that flushes after each sends them. */
        fun flushed(vararg events: String): List<ByteArray> {
            val out = Out()
            val gzip = compressor()
            val all =
                events.map {
                    gzip.compress(buffer(it.encodeToByteArray()), out.add)
                    gzip.flush(out.add)
                    out.take()
                }
            gzip.close()
            return all
        }

        /** How a stream of [flushed] events whose text is [text] ends: a final empty block, the checksum, the length. */
        fun lastOf(text: String): ByteArray = byteArrayOf(3, 0) + gzip(text).let { it.copyOfRange(it.size - 8, it.size) }
    }
}
