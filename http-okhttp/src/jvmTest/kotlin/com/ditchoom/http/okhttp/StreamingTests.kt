package com.ditchoom.http.okhttp

import com.ditchoom.http.Responded
import com.ditchoom.http.h2.server.Http2ServerExchange
import com.ditchoom.io.readEach
import com.ditchoom.io.write
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.Call
import okhttp3.EventListener
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody
import okio.BufferedSink
import java.io.IOException
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertTrue

/** Bodies stream both ways, the app's pace is the connection's, and a cancel from either side ends the other. */
class StreamingTests {
    private val rigs = mutableListOf<Rig>()

    @AfterTest
    fun end() = rigs.forEach { it.close() }

    private fun rig(
        onPiece: (Long) -> Unit = {},
        readsBody: Boolean = true,
        handler: suspend Http2ServerExchange.(Served) -> Responded,
    ): Rig = Rig(onPiece = onPiece, readsBody = readsBody, handler = handler).also { rigs += it }

    private val chunk = ByteArray(64 * 1024) { (it % 251).toByte() }

    /** A body of [chunks] pieces that [paces] hands over one by one: nothing of it is ever kept. */
    private fun generated(
        chunks: Int,
        type: String? = "application/octet-stream",
        between: (Int) -> Unit = {},
    ) = object : RequestBody() {
        override fun contentType() = type?.toMediaType()

        override fun contentLength() = chunks.toLong() * chunk.size

        override fun writeTo(sink: BufferedSink) {
            for (i in 0 until chunks) {
                sink.write(chunk)
                sink.flush()
                between(i)
            }
        }
    }

    private suspend fun Http2ServerExchange.streamOut(
        chunks: Int,
        written: AtomicLong,
        over: CompletableDeferred<Boolean>,
    ): Responded =
        try {
            respond(head(200, "content-type" to "application/octet-stream")) {
                for (i in 0 until chunks) {
                    val refused = write { writeBytes(chunk, 0, chunk.size) }.fold({ false }, { true })
                    if (refused) {
                        over.complete(false)
                        return@respond
                    }
                    written.incrementAndGet()
                }
                over.complete(true)
            }
        } finally {
            over.complete(false)
        }

    @Test
    fun aRequestBodyIsOnTheWireWhileTheAppStillWritesItAndIsNeverHeldWhole() {
        val serverGotSome = CountDownLatch(1)
        val rig = rig(onPiece = { if (it >= 256 * 1024) serverGotSome.countDown() }) { text("got ${it.bodyBytes}") }
        // The app writes 1 MiB and then WAITS until the server has bytes: held whole (or until writeTo returns), it would wait for ever.
        val seen = AtomicReference<Boolean>()
        val body =
            generated(64) { i ->
                if (i == 16) seen.set(serverGotSome.await(30, TimeUnit.SECONDS))
            }
        val response =
            rig.adapted
                .newCall(
                    Request
                        .Builder()
                        .url(rig.url("/up"))
                        .post(body)
                        .build(),
                ).execute()
        assertEquals(true, seen.get(), "the server had 256 KiB while the app was still writing")
        assertEquals("got ${64L * chunk.size}", response.use { it.body.string() })
    }

    @Test
    fun aResponseBodyIsReadAsItArrivesAndAReaderThatStopsHoldsTheServerBack() {
        val written = AtomicLong()
        val over = CompletableDeferred<Boolean>()
        val total = 4096 // 256 MiB
        val rig = rig { streamOut(total, written, over) }
        val response = rig.adapted.newCall(Request.Builder().url(rig.url("/down")).build()).execute()
        val first = ByteArray(chunk.size)
        response.body.source().readFully(first)
        assertTrue(first.contentEquals(chunk))
        // The app stops reading: the server cannot have sent it all, for the app is not taking it. Closing ends the stream, and the server's write fails.
        response.close()
        val finished = runBlocking { withTimeout(30_000) { over.await() } }
        assertEquals(false, finished, "the server's write was refused, so it did not write all of ${total * chunk.size} bytes")
        assertTrue(written.get() < total, "written ${written.get()} of $total")
    }

    @Test
    fun aWholeBigDownloadIsReadInOrderThroughASmallWindow() {
        val written = AtomicLong()
        val over = CompletableDeferred<Boolean>()
        val rig = rig { streamOut(512, written, over) } // 32 MiB
        val response = rig.adapted.newCall(Request.Builder().url(rig.url("/big")).build()).execute()
        var count = 0L
        var wrong = 0L
        response.body.use { body ->
            val source = body.source()
            val buffer = ByteArray(8192)
            while (true) {
                val n = source.read(buffer)
                if (n < 0) break
                for (i in 0 until n) if (buffer[i] != chunk[((count + i) % chunk.size).toInt()]) wrong++
                count += n
            }
        }
        assertEquals(512L * chunk.size, count)
        assertEquals(0L, wrong)
    }

    /** Cancels its call at the moment [at] of it, on the call's own thread: the order is the listener's, not the scheduler's. */
    private class CancelsAt(
        private val at: Moment,
    ) : EventListener() {
        enum class Moment { RequestBegins, RequestSent }

        override fun requestHeadersStart(call: Call) {
            if (at == Moment.RequestBegins) call.cancel()
        }

        override fun requestHeadersEnd(
            call: Call,
            request: Request,
        ) {
            if (at == Moment.RequestSent) call.cancel()
        }
    }

    /** What [client] throws for a call to [url] that ends by a cancel. */
    private fun canceledCall(
        client: OkHttpClient,
        url: String,
        whileItRuns: (Call) -> Unit = {},
    ): IOException {
        val call = client.newCall(Request.Builder().url(url).build())
        val thrown = CompletableFuture<Throwable>()
        Thread {
            try {
                call.execute().close()
                thrown.complete(AssertionError("the call was answered"))
            } catch (e: Throwable) {
                thrown.complete(e)
            }
        }.start()
        whileItRuns(call)
        val e = thrown.get(30, TimeUnit.SECONDS)
        assertTrue(call.isCanceled())
        return assertIs<IOException>(e)
    }

    /** Before its request is out a call ends the same way in both. The adapter's flight is not yet started at either moment. */
    @Test
    fun aCallCancelledBeforeItsRequestIsOutIsCanceledInBothClients() {
        val rig = rig { text("answered") }
        val listens = { client: OkHttpClient, at: CancelsAt.Moment -> client.newBuilder().eventListener(CancelsAt(at)).build() }
        assertEquals("Canceled", canceledCall(listens(rig.plain, CancelsAt.Moment.RequestBegins), rig.url("/early")).message)
        assertEquals("Canceled", canceledCall(listens(rig.adapted, CancelsAt.Moment.RequestBegins), rig.url("/early")).message)
        assertEquals("Canceled", canceledCall(listens(rig.adapted, CancelsAt.Moment.RequestSent), rig.url("/early")).message)
    }

    /**
     * Once the request is out, OkHttp's own HTTP/2 names the reset it sent (`stream was reset: CANCEL`), and the adapter says `Canceled` as
     * at every other moment. Both are an [IOException] of a call that says `isCanceled`.
     */
    @Test
    fun aCallCancelledWhileItWaitsForTheHeadEndsInBothClients() {
        val asked = Semaphore(0)
        val gate = CompletableDeferred<Unit>()
        val rig =
            rig {
                asked.release()
                gate.await()
                text("late")
            }
        // OkHttp's own stream belongs to its call from here on: a cancel resets it.
        val sent = Semaphore(0)
        val listener =
            object : EventListener() {
                override fun requestHeadersEnd(
                    call: Call,
                    request: Request,
                ) = sent.release()
            }
        val waiting = { client: OkHttpClient ->
            canceledCall(client.newBuilder().eventListener(listener).build(), rig.url("/wait")) { call ->
                assertTrue(asked.tryAcquire(30, TimeUnit.SECONDS), "the server has the request")
                assertTrue(sent.tryAcquire(30, TimeUnit.SECONDS), "the call has sent its request")
                call.cancel()
            }.message
        }
        try {
            assertEquals("stream was reset: CANCEL", waiting(rig.plain))
            assertEquals("Canceled", waiting(rig.adapted))
        } finally {
            gate.complete(Unit)
        }
    }

    @Test
    fun cancelOfARunningDownloadEndsTheReaderAndTheServer() {
        val written = AtomicLong()
        val over = CompletableDeferred<Boolean>()
        val rig = rig { streamOut(4096, written, over) }
        val call = rig.adapted.newCall(Request.Builder().url(rig.url("/down")).build())
        val response = call.execute()
        response.body.source().readByteArray(1000)
        call.cancel()
        val failure = assertFailsWith<IOException> { response.body.source().readByteArray() }
        assertEquals("Canceled", failure.message)
        assertEquals(false, runBlocking { withTimeout(30_000) { over.await() } })
    }

    @Test
    fun cancelOfARequestBodyThatNeverEndsEndsTheWriter() {
        val rig = rig { text("never") }
        val writing = CountDownLatch(1)
        val ended = CountDownLatch(1)
        val failure = AtomicReference<Throwable>()
        val endless =
            object : RequestBody() {
                override fun contentType() = "application/octet-stream".toMediaType()

                override fun writeTo(sink: BufferedSink) {
                    try {
                        while (true) {
                            sink.write(chunk)
                            sink.flush()
                            writing.countDown()
                        }
                    } catch (e: Throwable) {
                        failure.set(e)
                        throw e
                    } finally {
                        ended.countDown()
                    }
                }
            }
        val call =
            rig.adapted.newCall(
                Request
                    .Builder()
                    .url(rig.url("/forever"))
                    .post(endless)
                    .build(),
            )
        val result = AtomicReference<Throwable>()
        val thread = Thread { result.set(runCatching { call.execute().close() }.exceptionOrNull()) }
        thread.start()
        assertTrue(writing.await(30, TimeUnit.SECONDS))
        call.cancel()
        assertTrue(ended.await(30, TimeUnit.SECONDS), "the app's writer was ended")
        thread.join(30_000)
        assertTrue(failure.get() is IOException, "${failure.get()}")
        assertTrue(result.get() is IOException, "${result.get()}")
    }

    @Test
    fun enqueueReturnsAtOnceAndTheCallbackComesFromTheDispatcher() {
        val gate = CompletableDeferred<Unit>()
        val rig =
            rig {
                gate.await()
                text("later")
            }
        val callback = CountDownLatch(1)
        val answeredOn = AtomicReference<Thread>()
        val body = AtomicReference<String>()
        rig.adapted.newCall(Request.Builder().url(rig.url("/q")).build()).enqueue(
            object : okhttp3.Callback {
                override fun onFailure(
                    call: okhttp3.Call,
                    e: IOException,
                ) = callback.countDown()

                override fun onResponse(
                    call: okhttp3.Call,
                    response: okhttp3.Response,
                ) {
                    answeredOn.set(Thread.currentThread())
                    body.set(response.use { it.body.string() })
                    callback.countDown()
                }
            },
        )
        // enqueue returned while the server still holds the answer: nothing of the caller's thread waited for it.
        assertEquals(1, callback.count)
        gate.complete(Unit)
        assertTrue(callback.await(30, TimeUnit.SECONDS))
        assertEquals("later", body.get())
        assertTrue(answeredOn.get() !== Thread.currentThread())
    }

    @Test
    fun aBodyBothSidesWriteAtOnceWorksOverHttp2() {
        val rig =
            rig(readsBody = false) {
                respond(head(200, "content-type" to "text/plain")) {
                    request.body.readEach { this@respond.write(this).let { } }
                }
            }
        for (client in listOf(rig.plain, rig.adapted)) {
            val sinkOut = AtomicReference<BufferedSink>()
            val ready = CountDownLatch(1)
            val duplex =
                object : RequestBody() {
                    override fun contentType() = "text/plain".toMediaType()

                    override fun isDuplex() = true

                    override fun writeTo(sink: BufferedSink) {
                        sinkOut.set(sink)
                        ready.countDown()
                    }
                }
            val answer = java.util.concurrent.CompletableFuture<okhttp3.Response>()
            val thread =
                Thread {
                    answer.complete(
                        client
                            .newCall(
                                Request
                                    .Builder()
                                    .url(rig.url("/duplex"))
                                    .post(duplex)
                                    .build(),
                            ).execute(),
                    )
                }
            thread.start()
            assertTrue(ready.await(30, TimeUnit.SECONDS))
            val sink = sinkOut.get()
            sink.writeUtf8("one")
            sink.flush()
            val response = answer.get(30, TimeUnit.SECONDS)
            val source = response.body.source()
            // The server answers "one" while the request is still open.
            assertEquals("one", source.readUtf8(3))
            sink.writeUtf8("two")
            sink.close()
            assertEquals("two", source.readUtf8())
            response.close()
        }
    }
}
