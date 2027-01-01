@file:OptIn(ExperimentalCoroutinesApi::class, com.ditchoom.buffer.InternalBufferApi::class)

package com.ditchoom.http.client

import com.ditchoom.address.BindTo
import com.ditchoom.address.Port
import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.MiB
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.managed
import com.ditchoom.buffer.pool.ByteSegments
import com.ditchoom.buffer.pool.forEachRunInPlace
import com.ditchoom.buffer.writeText
import com.ditchoom.http.HttpVersion
import com.ditchoom.http.Method
import com.ditchoom.http.ResponseHead
import com.ditchoom.http.Status
import com.ditchoom.http.Versions
import com.ditchoom.http.client.ClientRig.Companion.PLAIN
import com.ditchoom.http.h2.server.serveHttp2
import com.ditchoom.http.server.HttpServerOptions
import com.ditchoom.http.serving.withDispatcher
import com.ditchoom.http.testkit.httpClient
import com.ditchoom.io.KeptBytes
import com.ditchoom.io.Lent
import com.ditchoom.io.ReceiveStream
import com.ditchoom.io.read
import com.ditchoom.io.readEach
import com.ditchoom.io.retainAll
import com.ditchoom.io.write
import com.ditchoom.sansio.Fields
import com.ditchoom.sansio.TransferTotal
import com.ditchoom.tcp.ServerTls
import com.ditchoom.tcp.transport
import com.ditchoom.testkit.net.FakeNetwork
import com.ditchoom.testkit.net.bindTcp
import com.ditchoom.transport.ConnectionScope
import com.ditchoom.transport.Shutdown
import com.ditchoom.transport.TransportConfig
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.yield
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

/**
 * An app that keeps the pieces of an answer, all of them ([retainAll]) or by hand (`retain()`), on a connection that may hold much less than
 * the answer: what is kept is the app's, so the connection reads on, whatever is kept and however long.
 */
class KeptContentTest {
    private val memory = CountedMemory()
    private var config = holding(HELD)

    private fun holding(bytes: Int) =
        TransportConfig.Default
            .withIo(TransportConfig.Default.io.withReadBufferSize(READ_BUFFER.bytes))
            .withBufferFactory(memory)
            .withHeldBytes(bytes.bytes)

    /** What the content has at [at]: no two read buffers have the same. */
    private fun octetAt(at: Long): Byte = (at xor (at shr 8) xor (at shr 16)).toByte()

    private fun content(
        size: Int,
        from: Int = 0,
    ): PlatformBuffer {
        val all = BufferFactory.managed().allocate(size.bytes)
        for (i in 0 until size) all.writeByte(octetAt((from + i).toLong()))
        all.resetForRead()
        return all
    }

    /** A server that answers every request over HTTP/1.1 with [size] octets, and a client of it. */
    private fun TestScope.http1(
        size: Int,
        settings: HttpSettings = HttpSettings.Default,
        answer: suspend (suspend (PlatformBuffer) -> Unit) -> Unit = { it(content(size)) },
    ): HttpClient {
        val net = FakeNetwork(this)
        net.host("files.test") {
            for (port in listOf(80, 443)) {
                launch {
                    net
                        .bindTcp(BindTo.anyAddress(Port(port)), ServerTls.Plaintext, config = net.config()) {
                            serve {
                                readEach {
                                    skip()
                                    this@serve.write { writeText("HTTP/1.1 200 OK\r\ncontent-length: $size\r\n\r\n") }.let { }
                                    answer { this@serve.write(it).let { } }
                                }.let { }
                            }
                        }.let { }
                }
            }
        }
        return net.httpClient(ConnectionScope(backgroundScope, net.config(config)), settings)
    }

    /** As [http1], over HTTP/2; the server, which may hold as little, gives [onUpload] what a request brings first. */
    private fun TestScope.http2(
        size: Int,
        onUpload: suspend ReceiveStream.() -> Unit = {},
        answer: suspend (suspend (PlatformBuffer) -> Unit) -> Unit = { it(content(size)) },
    ): HttpClient {
        val net = FakeNetwork(this)
        val served = ConnectionScope(backgroundScope, net.config(config))
        val pump = StandardTestDispatcher(testScheduler)
        val options = HttpServerOptions.Default.withDispatcher(pump)
        net.host("files.test") {
            launch {
                net
                    .bindTcp(BindTo.anyAddress(Port(80)), ServerTls.Plaintext, config = net.config()) {
                        serve {
                            served
                                .serveHttp2(transport(net.config(config)), options) {
                                    request.body.onUpload()
                                    respond(ResponseHead(Status(200), HttpVersion.Http2, Fields.Empty)) { answer { write(it).let { } } }
                                }.let { }
                        }
                    }.let { }
            }
        }
        return net.httpClient(
            ConnectionScope(backgroundScope, net.config(config)),
            HttpSettings.Default.withVersions(Versions.Only(HttpVersion.Http2)),
        )
    }

    private fun checkOctets(
        run: ReadBuffer,
        from: Long,
    ) {
        for (i in 0 until run.remaining()) assertEquals(octetAt(from + i), run[run.position() + i], "octet ${from + i}")
    }

    private fun assertWhole(
        kept: KeptBytes,
        size: Int,
    ) {
        var at = 0L
        kept.forEachRun {
            checkOctets(it, at)
            at += it.remaining()
        }
        assertEquals(size.toLong(), at)
    }

    private suspend fun readsAll(
        http: HttpClient,
        url: String,
        size: Int = MANY_TIMES,
    ): KeptBytes = http.get(url) { body.retainAll(8.MiB).fold({ it }, { throw AssertionError("not kept: $it") }) }.success()

    @Test
    fun anAnswerOfManyTimesWhatTheConnectionMayHoldIsKeptWhole() =
        runTest {
            val http = http1(MANY_TIMES)
            val before = memory.heldBytes
            val kept = readsAll(http, "http://files.test/")
            assertWhole(kept, MANY_TIMES)
            val most = MANY_TIMES + MANY_TIMES / 8 + 2 * HELD
            assertTrue(memory.heldBytes - before <= most, "${memory.heldBytes - before} bytes hold an answer of $MANY_TIMES")
            kept.close()
        }

    @Test
    fun soIsOneThatCameThroughTls() = runTest { readsAll(http1(MANY_TIMES), "https://files.test/").use { assertWhole(it, MANY_TIMES) } }

    @Test
    fun soIsOneOverHttp2() = runTest { readsAll(http2(MANY_TIMES), "http://files.test/").use { assertWhole(it, MANY_TIMES) } }

    @Test
    fun soIsAnUploadToAnHttp2Server() =
        runTest {
            var kept: KeptBytes? = null
            val http = http2(size = 1, onUpload = { kept = retainAll(8.MiB).fold({ it }, { throw AssertionError("not kept: $it") }) })
            val all = content(MANY_TIMES)
            val upload = HttpContent.streamed("text/plain", TransferTotal.Known(MANY_TIMES.bytes)) { write(all).let { } }
            http.send(HttpRequest.of(Method.Post, "http://files.test/").withContent(upload)) { body.count() }.success()
            assertWhole(kept!!, MANY_TIMES)
            kept.close()
        }

    /** An answer that is decoded whole is the client's, which joins it. */
    @Test
    fun soIsOneThatIsDecoded() =
        runTest {
            for (http in listOf(http1(MANY_TIMES), http2(MANY_TIMES))) {
                assertTrue(http.get("http://files.test/", Bodies.Text).success().isNotEmpty())
            }
        }

    /** The least a connection holds is two read buffers. */
    @Test
    fun soIsOneOnAConnectionThatHoldsTheLeast() =
        runTest {
            val least = http1(MANY_TIMES, HttpSettings.Default.withHeldBytes(1.bytes))
            readsAll(least, "http://files.test/").use { assertWhole(it, MANY_TIMES) }
        }

    @Test
    fun theAnswersOfManyCallsMayBeKeptForEver() =
        runTest {
            for (http in listOf(http1(HELD / 2), http2(HELD / 2))) {
                val kept = ArrayList<KeptBytes>()
                repeat(8) { kept += readsAll(http, "http://files.test/", HELD / 2) }
                for (one in kept) assertWhole(one, HELD / 2)
                for (one in kept) one.close()
            }
        }

    @Test
    fun anAppThatKeepsEachPieceByHandGetsAllOfThem() =
        runTest {
            for (http in listOf(http1(MANY_TIMES), http2(MANY_TIMES))) {
                val kept = ArrayList<ByteSegments>()
                http.get("http://files.test/") { body.readEach { kept += retain() }.let { } }.success()
                var at = 0L
                for (piece in kept) {
                    piece.forEachRun {
                        checkOctets(it, at)
                        at += it.remaining()
                    }
                }
                assertEquals(MANY_TIMES.toLong(), at)
                for (piece in kept) piece.close()
            }
        }

    /** What an app keeps, far more than the connection may hold, never hides that the server says nothing more. */
    @Test
    fun aServerThatStopsInTheMiddleIsFoundSilentWhileItsAnswerIsKept() =
        runTest {
            val half: suspend (suspend (PlatformBuffer) -> Unit) -> Unit = { write ->
                write(content(MANY_TIMES / 2))
                awaitCancellation()
            }
            for (http in listOf(http1(MANY_TIMES, answer = half), http2(MANY_TIMES, answer = half))) {
                val kept = ArrayList<ByteSegments>()
                val began = testScheduler.currentTime
                val end = http.get("http://files.test/") { body.readEach { kept += retain() } }
                assertEquals(10.seconds.inWholeMilliseconds, testScheduler.currentTime - began, "$end")
                assertEquals(MANY_TIMES / 2L, kept.sumOf { it.size.inWholeBytes })
                for (piece in kept) piece.close()
            }
        }

    /**
     * Each of many calls has a part of a message and waits for the rest: a read that waits holds none of the connection's read buffers, or the
     * rest of no message would ever come. Nobody left anything unread, so nobody else could end it.
     */
    @Test
    fun callsThatEachWaitForTheRestOfAMessageGetIt() =
        runTest {
            val rest = CompletableDeferred<Unit>()
            val part = READ_BUFFER / 2
            val http =
                http2(size = 0) { write ->
                    write(content(part))
                    rest.await()
                    write(content(part))
                }
            val calls =
                List(2 * HELD / READ_BUFFER) {
                    async { http.get("http://files.test/") { body.read(atLeast = 2 * part) { remaining.also { skip() } } }.success() }
                }
            runCurrent()
            rest.complete(Unit)
            for (call in calls) assertEquals(2 * part, call.await().fold({ it }, { throw AssertionError("$it") }))
        }

    /**
     * Calls at once that keep, read, leave and join what comes as a dice says, or are left in the middle by a throw or a cancel, against the content
     * as it is. What is kept is looked at last, also after its connection is gone, and then all memory is back.
     */
    @Test
    fun whateverIsKeptAndReadEveryOctetComesOnceAndInOrder() =
        runTest {
            for (seed in 0 until SEEDS) mixed(seed)
        }

    private suspend fun TestScope.mixed(seed: Int) {
        val dice = Random(seed)
        config = holding(listOf(1, 3, 5, 16, 64)[dice.nextInt(5)] * READ_BUFFER)
        val size = dice.nextInt(1, 30 * READ_BUFFER)
        val most = listOf(30, 300, 3000, size)[dice.nextInt(4)]
        val over2 = dice.nextBoolean()
        val url = if (!over2 && dice.nextBoolean()) "https://files.test/" else "http://files.test/"
        val answer: suspend (suspend (PlatformBuffer) -> Unit) -> Unit = { write ->
            val cuts = Random(seed)
            var at = 0
            while (at < size) {
                val n = minOf(size - at, cuts.nextInt(1, most + 1))
                write(content(n, at))
                at += n
            }
        }
        val before = memory.held
        val http = if (over2) http2(size, answer = answer) else http1(size, answer = answer)
        val kept = ArrayList<Piece>()
        val calls = List(dice.nextInt(1, 6)) { launch { mixes(http, url, size, Random(dice.nextInt()), kept) } }
        if (dice.nextInt(4) == 0) {
            repeat(dice.nextInt(1, 40)) { yield() }
            calls.first().cancel()
        }
        for (call in calls) call.join()
        for (piece in kept) piece.check()
        http.shutdown(Shutdown.Immediate).let { }
        runCurrent()
        for (piece in kept) piece.check()
        for (piece in kept) piece.bytes.close()
        backgroundScope.coroutineContext[Job]!!.children.forEach { it.cancelAndJoin() }
        assertEquals(before, memory.held, "seed $seed: all memory is back")
    }

    private inner class Piece(
        val bytes: ByteSegments,
        private val from: Long,
    ) {
        fun check() {
            var at = from
            bytes.forEachRunInPlace {
                checkOctets(it, at)
                at += it.remaining()
            }
        }
    }

    private class Enough : Exception()

    private suspend fun mixes(
        http: HttpClient,
        url: String,
        size: Int,
        dice: Random,
        kept: MutableList<Piece>,
    ) {
        val leaves = if (dice.nextInt(4) == 0) dice.nextInt(1, size + 1) else Int.MAX_VALUE
        try {
            http
                .get(url) {
                    var at = 0L
                    while (true) {
                        val left = size - at
                        val atLeast = if (left > 1 && dice.nextInt(4) == 0) dice.nextInt(1, minOf(left, 5L * READ_BUFFER).toInt()) else 1
                        val read =
                            body.read(atLeast = atLeast) {
                                val took = takes(at, dice, kept)
                                at += took
                                if (at >= leaves) throw Enough()
                                took
                            }
                        if (read.fold({ false }, { true })) break
                    }
                    assertEquals(size.toLong(), at)
                }.success()
        } catch (_: Enough) {
        }
    }

    /** Reads, keeps or skips some of what is lent, the content from [at] on: how many octets. */
    private fun Lent.takes(
        at: Long,
        dice: Random,
        kept: MutableList<Piece>,
    ): Int {
        val all = remaining
        val some = if (dice.nextInt(3) == 0) all else dice.nextInt(1, all + 1)
        if (dice.nextInt(3) > 0) {
            for (i in 0 until some) assertEquals(octetAt(at + i), this[i], "octet ${at + i}")
            skip(some)
            if (dice.nextInt(3) > 0 || some == all) return some
            kept += Piece(retain(), at + some)
        } else {
            kept += Piece(retain(), at)
        }
        if (dice.nextInt(3) == 0) {
            val one = kept.removeAt(dice.nextInt(kept.size))
            one.check()
            one.bytes.close()
        }
        return all
    }

    /**
     * The server sends an answer that its app does not read yet, and takes no more of the upload, as it waits for its answer to go: the link
     * has no memory left to read into. That is no silence of the server's; it is one once the link reads again.
     */
    @Test
    fun aServerThatIsNotReadIsNotSilent() =
        runTest {
            val rig = ClientRig()
            val reads = CompletableDeferred<Unit>()
            val upload =
                HttpContent.streamed(
                    "text/plain",
                    TransferTotal.Known(UPLOAD.bytes),
                ) { write { writeText("x".repeat(UPLOAD)) }.let { } }
            val call =
                async {
                    rig.http.send(HttpRequest.of(Method.Post, "$PLAIN/x").withContent(upload)) {
                        reads.await()
                        body.readEach { skip() }
                    }
                }
            runCurrent()
            val server = rig.link(PLAIN, room = 1000)
            runCurrent()
            server.feed("HTTP/1.1 200 OK\r\nContent-Length: 1000\r\n\r\nfirst")
            assertFalse(server.isEnded)
            server.starveReads(true)
            pass(rig, 1.minutes)
            assertFalse(server.isEnded, "nothing that the server does can be seen")
            server.starveReads(false)
            pass(rig, 9.seconds)
            assertFalse(server.isEnded, "it has been read for 9 s")
            pass(rig, 1.seconds)
            assertTrue(server.isEnded, "and said nothing for 10")
            reads.complete(Unit)
            call.await().let { }
            rig.cut()
        }

    private companion object {
        const val READ_BUFFER = 1024
        const val HELD = 16 * READ_BUFFER
        const val MANY_TIMES = 8 * HELD
        const val UPLOAD = 50_000
        const val SEEDS = 50
    }
}
