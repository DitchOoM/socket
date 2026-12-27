@file:OptIn(
    ExperimentalCoroutinesApi::class,
    com.ditchoom.io.InternalIoApi::class,
    EngineApi::class,
    com.ditchoom.transport.InternalSocketApi::class,
)

package com.ditchoom.http.client

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.WriteBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.managed
import com.ditchoom.buffer.writeText
import com.ditchoom.http.HttpVersion
import com.ditchoom.http.Method
import com.ditchoom.http.Silent
import com.ditchoom.http.SilentWait
import com.ditchoom.http.Versions
import com.ditchoom.http.api.HttpResult
import com.ditchoom.io.ByteLink
import com.ditchoom.io.LinkReads
import com.ditchoom.io.LinkWrites
import com.ditchoom.io.Portion
import com.ditchoom.io.drive
import com.ditchoom.io.readEach
import com.ditchoom.io.write
import com.ditchoom.outcome.End
import com.ditchoom.outcome.EndCode
import com.ditchoom.outcome.Failure
import com.ditchoom.sansio.Clock
import com.ditchoom.sansio.Driven
import com.ditchoom.sansio.EngineApi
import com.ditchoom.sansio.Limits
import com.ditchoom.sansio.LinkInfo
import com.ditchoom.sansio.TransferTotal
import com.ditchoom.sansio.Transport
import com.ditchoom.testkit.virtualClocks
import com.ditchoom.transport.ConnectionScope
import com.ditchoom.transport.Shutdown
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * A large transfer that is still moving is not silent, however it was handed over: the silence limit counts from the last byte the link
 * took, so a body in one buffer over a slow link goes on past the limit, and one the peer stops taking ends a limit after its last byte.
 * One contract for every version that runs over a byte link; HTTP/3's is `Http3SlowTransferTest`.
 */
internal abstract class SlowTransferContract {
    abstract val version: HttpVersion

    /** A server that answers 200 with [download] bytes once the whole request came. */
    abstract fun server(
        upload: Int,
        download: Int,
    ): SlowServer

    private class Ran(
        val result: HttpResult<Int>,
        val took: Duration,
        val link: SlowLink,
    )

    private suspend fun TestScope.run(
        request: HttpRequest,
        up: Pace = Pace.AtOnce,
        down: Pace = Pace.AtOnce,
        upload: Int = 0,
        download: Int = 0,
    ): Ran {
        val link = SlowLink(up, down, server(upload, download))
        return onOneConnection(link) { http ->
            val began = testScheduler.currentTime
            val result = http.count(request)
            Ran(result, (testScheduler.currentTime - began).milliseconds, link)
        }
    }

    protected suspend fun <R> TestScope.onOneConnection(
        link: SlowLink,
        block: suspend (HttpClient) -> R,
    ): R {
        val owner = ConnectionScope(CoroutineScope(SupervisorJob()))
        val settings =
            HttpSettings.Default
                .withDispatcher(StandardTestDispatcher(testScheduler))
                .withVersions(Versions.Only(version))
        val http = owner.httpClientOver(TransportDials(SlowTransport(link, testScheduler.virtualClocks().monotonic)), settings)
        return block(http).also { http.shutdown(Shutdown.Immediate).let { } }
    }

    /** Sends [request] and counts the bytes of its answer. */
    protected suspend fun HttpClient.count(request: HttpRequest): HttpResult<Int> =
        send(request) {
            var got = 0
            body
                .readEach {
                    got += remaining
                    skip()
                }.let { }
            got
        }

    private fun post(): HttpRequest = HttpRequest.of(Method.Post, URL)

    protected fun whole(size: Int): HttpRequest = post().withContent(HttpContent.of(Bodies.PlainText, "x".repeat(size)))

    private fun streamedInOneWrite(size: Int): HttpRequest =
        post().withContent(
            HttpContent.streamed("text/plain", TransferTotal.Known(size.bytes)) { write { writeText("x".repeat(size)) }.let { } },
        )

    private fun Ran.assertWent(longerThan: Duration) {
        assertIs<HttpResult.Success<*>>(result, "after $took: $result")
        assertTrue(took > longerThan, "it took $took: the row says nothing about the limit")
    }

    @Test
    fun fiveMegabytesInOneBufferOverASlowSteadyLinkArrive() =
        runTest { run(whole(FIVE_MB), up = Pace.Steady(200_000), upload = FIVE_MB).assertWent(longerThan = 20.seconds) }

    @Test
    fun fiveMegabytesInOneWriteOfAStreamedBodyArrive() =
        runTest { run(streamedInOneWrite(FIVE_MB), up = Pace.Steady(200_000), upload = FIVE_MB).assertWent(longerThan = 20.seconds) }

    @Test
    fun aPeerThatGrantsSixtyFourKibibytesEverySixSecondsIsNotSilent() =
        runTest {
            run(whole(ONE_MB), up = Pace.Granted(64 * 1024, every = 6.seconds), upload = ONE_MB).assertWent(longerThan = 60.seconds)
        }

    @Test
    fun aBodyLargerThanTheLinksWholeQueueArrives() =
        runTest { run(whole(TWENTY_MB), up = Pace.Steady(1_000_000), upload = TWENTY_MB).assertWent(longerThan = 15.seconds) }

    @Test
    fun aPeerThatStopsTakingEndsTheCallALimitAfterItsLastByte() =
        runTest {
            val ran = run(whole(FIVE_MB), up = Pace.Stops(after = 1_000_000), upload = FIVE_MB)
            val silent = assertIs<Silent>(assertIs<HttpResult.NoResponse>(ran.result, "${ran.result}").why)
            assertEquals(SilentWait.Upload, silent.wait)
            assertEquals(10.seconds, ran.took)
        }

    @Test
    fun aServerThatTookEverythingAndSaysNothingEndsTheCallALimitAfterTheLastByte() =
        runTest {
            val ran = run(whole(FIVE_MB), up = Pace.Steady(200_000), upload = Int.MAX_VALUE)
            val silent = assertIs<Silent>(assertIs<HttpResult.NoResponse>(ran.result, "${ran.result}").why)
            assertEquals(SilentWait.Head, silent.wait)
            val sending = 1.seconds * (FIVE_MB / 200_000.0)
            assertTrue(ran.took >= sending + 10.seconds && ran.took < sending + 11.seconds, "it ended after ${ran.took}")
        }

    @Test
    fun fiveMegabytesDownASlowSteadyLinkArrive() =
        runTest {
            val ran = run(HttpRequest.of(Method.Get, URL), down = Pace.Steady(200_000), download = FIVE_MB)
            ran.assertWent(longerThan = 20.seconds)
            assertEquals(FIVE_MB, (ran.result as HttpResult.Success).value)
        }

    private companion object {
        const val URL = "http://slow.test/x"
        const val FIVE_MB = 5_000_000
        const val ONE_MB = 1_000_000
        const val TWENTY_MB = 20_000_000
    }
}

internal class Http11SlowTransferTest : SlowTransferContract() {
    override val version: HttpVersion get() = HttpVersion.Http11

    override fun server(
        upload: Int,
        download: Int,
    ): SlowServer {
        val head = StringBuilder()
        var content = 0L
        var isAnswered = false
        return SlowServer { bytes, link ->
            while (bytes.hasRemaining() && !head.endsWith("\r\n\r\n")) head.append(bytes.readByte().toInt().toChar())
            if (head.endsWith("\r\n\r\n")) {
                content += bytes.remaining()
                bytes.position(bytes.limit())
                if (content == upload.toLong() && !isAnswered) {
                    isAnswered = true
                    link.says(ascii("HTTP/1.1 200 OK\r\nContent-Length: $download\r\n\r\n" + "y".repeat(download)))
                }
            }
        }
    }
}

internal class Http2SlowTransferTest : SlowTransferContract() {
    override val version: HttpVersion get() = HttpVersion.Http2

    /** RFC 9113: reads the preface and the frames, grants what it read back at once, and answers when the request's content is whole. */
    override fun server(
        upload: Int,
        download: Int,
    ): SlowServer = script(upload, download, GRANTS_ALL)

    /** On one connection the first call's stream never gets more room than it began with, while the second one's upload moves for 25 s. */
    @Test
    fun anotherCallsUploadIsNoProgressOfACallWhoseOwnWindowStaysShut() =
        runTest {
            onOneConnection(SlowLink(Pace.Steady(200_000), Pace.AtOnce, script(upload = 5_000_000, download = 0, starved = 1))) { http ->
                val began = testScheduler.currentTime
                val shut =
                    async {
                        val result = http.count(whole(5_000_000))
                        result to (testScheduler.currentTime - began).milliseconds
                    }
                runCurrent()
                val moving = async { http.count(whole(5_000_000)) }
                val (result, took) = shut.await()
                val silent = assertIs<Silent>(assertIs<HttpResult.NoResponse>(result, "after $took: $result").why)
                assertEquals(SilentWait.Upload, silent.wait)
                assertTrue(took < 12.seconds, "it ended after $took")
                assertIs<HttpResult.Success<*>>(moving.await())
            }
        }

    /** [starved]: the stream that is never given more room. */
    private fun script(
        upload: Int,
        download: Int,
        starved: Int,
    ): SlowServer {
        val header = ArrayList<Int>()
        var preface = PREFACE
        var left = 0
        var type = 0
        var flags = 0
        var stream = 0
        var content = 0L
        // What the client let this side send, on the connection and on its one stream.
        var connectionWindow = 65_535L
        var streamWindow = 65_535L
        var owed = 0
        var answered = 0
        var increment = 0L
        val setting = ArrayList<Int>()

        fun send(link: SlowLink) {
            while (owed > 0) {
                val n = minOf(owed.toLong(), connectionWindow, streamWindow, 16_384L).toInt()
                if (n <= 0) return
                owed -= n
                connectionWindow -= n
                streamWindow -= n
                link.says(frame(n, DATA, if (owed == 0) END_STREAM else 0, answered) { repeat(n) { writeByte('y'.code.toByte()) } })
            }
        }

        fun ended(link: SlowLink) {
            when (type) {
                SETTINGS ->
                    if (flags and ACK == 0) {
                        link.says(frame(0, SETTINGS, 0, 0) { })
                        link.says(frame(0, SETTINGS, ACK, 0) { })
                    }
                WINDOW_UPDATE -> {
                    if (stream == 0) connectionWindow += increment else streamWindow += increment
                    send(link)
                }
                HEADERS, DATA ->
                    if (flags and END_STREAM != 0 && content == upload.toLong()) {
                        owed = download
                        answered = stream
                        link.says(
                            frame(
                                1,
                                HEADERS,
                                END_HEADERS or
                                    if (download ==
                                        0
                                    ) {
                                        END_STREAM
                                    } else {
                                        0
                                    },
                                stream,
                            ) { writeByte(0x88.toByte()) },
                        )
                        send(link)
                    }
            }
        }
        return SlowServer { bytes, link ->
            while (bytes.hasRemaining()) {
                if (preface > 0) {
                    bytes.readByte()
                    preface--
                    continue
                }
                if (header.size < 9) {
                    header.add(bytes.readByte().toInt() and 0xFF)
                    if (header.size < 9) continue
                    left = (header[0] shl 16) or (header[1] shl 8) or header[2]
                    type = header[3]
                    flags = header[4]
                    stream = header[8]
                    increment = 0
                    if (left > 0) continue
                } else {
                    val n = minOf(left, bytes.remaining())
                    if (type == WINDOW_UPDATE) {
                        repeat(n) { increment = (increment shl 8) or (bytes.readByte().toLong() and 0xFF) }
                    } else if (type == SETTINGS) {
                        repeat(n) {
                            setting.add(bytes.readByte().toInt() and 0xFF)
                            if (setting.size == 6) {
                                val value = setting.drop(2).fold(0L) { sum, b -> (sum shl 8) or b.toLong() }
                                if (setting[1] == INITIAL_WINDOW_SIZE) streamWindow = value
                                setting.clear()
                            }
                        }
                    } else {
                        bytes.position(bytes.position() + n)
                    }
                    left -= n
                    if (type == DATA && n > 0) {
                        if (stream != starved) content += n
                        for (id in listOf(0, stream)) if (id != starved) link.says(frame(4, WINDOW_UPDATE, 0, id) { writeInt(n) })
                    }
                    if (left > 0) continue
                }
                header.clear()
                ended(link)
            }
        }
    }

    private fun frame(
        length: Int,
        type: Int,
        flags: Int,
        stream: Int,
        payload: com.ditchoom.buffer.PlatformBuffer.() -> Unit,
    ): ReadBuffer {
        val b = BufferFactory.managed().allocate((9 + length).bytes)
        b.writeByte((length shr 16).toByte())
        b.writeByte((length shr 8).toByte())
        b.writeByte(length.toByte())
        b.writeByte(type.toByte())
        b.writeByte(flags.toByte())
        b.writeInt(stream)
        b.payload()
        b.resetForRead()
        return b
    }

    private companion object {
        const val PREFACE = 24
        const val GRANTS_ALL = -1
        const val DATA = 0
        const val HEADERS = 1
        const val SETTINGS = 4
        const val WINDOW_UPDATE = 8
        const val INITIAL_WINDOW_SIZE = 4
        const val ACK = 1
        const val END_STREAM = 1
        const val END_HEADERS = 4
    }
}

private fun ascii(text: String): ReadBuffer {
    val b = BufferFactory.managed().allocate(text.length.bytes)
    b.writeText(text)
    b.resetForRead()
    return b
}

/** How fast a [SlowLink] takes what the client writes. */
internal interface Pace {
    /** Returns once the link has taken [bytes] more. */
    suspend fun take(bytes: Int)

    /** [perSecond] bytes, always moving. */
    class Steady(
        private val perSecond: Int,
    ) : Pace {
        override suspend fun take(bytes: Int) = delay(1.seconds * (bytes.toDouble() / perSecond))
    }

    /** The peer opens [grant] more bytes of room every [every], and none in between. */
    class Granted(
        private val grant: Int,
        private val every: Duration,
    ) : Pace {
        private var room = grant

        override suspend fun take(bytes: Int) {
            var left = bytes
            while (true) {
                val now = minOf(left, room)
                room -= now
                left -= now
                if (left == 0) return
                delay(every)
                room += grant
            }
        }
    }

    /** At once, until [after] bytes; then never again. */
    class Stops(
        private val after: Int,
    ) : Pace {
        private var taken = 0

        override suspend fun take(bytes: Int) {
            taken += bytes
            if (taken > after) awaitCancellation()
        }
    }

    object AtOnce : Pace {
        override suspend fun take(bytes: Int) = Unit
    }
}

/** What the server does with the bytes the client sent, one at a time, and says back through [SlowLink.says]. */
internal fun interface SlowServer {
    fun got(
        bytes: ReadBuffer,
        link: SlowLink,
    )
}

/**
 * A link with a pace, as an engine whose write takes one buffer of any size: a write is over when the link has taken every byte it was
 * given, and says nothing before. Time is the test's.
 */
internal class SlowLink(
    private val up: Pace,
    private val down: Pace,
    private val server: SlowServer,
) : ByteLink {
    private val arrivals = Channel<ReadBuffer>(Channel.UNLIMITED)
    private var current: ReadBuffer = ReadBuffer.EMPTY_BUFFER

    /** The largest write the link was given in one call. */
    var largestWrite = 0
        private set

    /** The server sends [bytes], which are this link's from here. */
    fun says(bytes: ReadBuffer) = arrivals.trySend(bytes).let { }

    override val info: LinkInfo get() = LinkInfo.ByteStream

    override suspend fun read(
        into: WriteBuffer,
        to: LinkReads,
    ) {
        if (!current.hasRemaining()) {
            current = arrivals.receiveCatching().getOrNull() ?: return to.ended(End.WeClosed(EndCode.None))
        }
        val n = minOf(into.remaining(), current.remaining(), LARGEST_READ)
        down.take(n)
        val limit = current.limit()
        current.setLimit(current.position() + n)
        into.write(current)
        current.setLimit(limit)
        to.bytes(n)
    }

    override suspend fun write(
        portion: Portion,
        to: LinkWrites,
    ) {
        var all = 0
        for (s in portion.segments) all += s.remaining()
        largestWrite = maxOf(largestWrite, all)
        up.take(all)
        for (s in portion.segments) server.got(s, this)
        to.written()
    }

    override suspend fun finish(to: LinkWrites) = to.written()

    override fun stop(code: EndCode) = Unit

    override suspend fun abort(code: EndCode) = close()

    override suspend fun close() {
        arrivals.close()
    }

    private companion object {
        const val LARGEST_READ = 16 * 1024
    }
}

/** Runs the session on [link], with the library's own pump. */
internal class SlowTransport(
    val link: SlowLink,
    override val clock: Clock,
) : Transport {
    override val memory: BufferFactory = BufferFactory.managed()

    override suspend fun run(session: Driven): Failure = drive(link, session, clock, Limits.Default, (16 * 1024).bytes, memory)
}
