@file:Suppress("ktlint:standard:backing-property-naming")
@file:OptIn(
    com.ditchoom.sansio.ExperimentalSansIoApi::class,
    com.ditchoom.sansio.InternalSansIoApi::class,
    com.ditchoom.http.ExperimentalHttpApi::class,
    com.ditchoom.http.InternalHttpApi::class,
)

package com.ditchoom.http.h2

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.managed
import com.ditchoom.http.ExchangeProgress
import com.ditchoom.http.MessageContent
import com.ditchoom.http.Method
import com.ditchoom.http.RequestHead
import com.ditchoom.outcome.End
import com.ditchoom.sansio.Acked
import com.ditchoom.sansio.CallBuilder
import com.ditchoom.sansio.Nanos
import com.ditchoom.sansio.Op
import com.ditchoom.sansio.OpResult
import com.ditchoom.sansio.Replaying
import com.ditchoom.sansio.Seq
import com.ditchoom.sansio.Session
import com.ditchoom.sansio.TransferCallback
import com.ditchoom.sansio.TransferChange
import com.ditchoom.sansio.TransferProgress
import com.ditchoom.sansio.TransferState
import com.ditchoom.sansio.TransferTotal
import com.ditchoom.sansio.testkit.MachineHarness
import com.ditchoom.sansio.testkit.VirtualClock
import com.ditchoom.sansio.testkit.VirtualTransport
import com.ditchoom.sansio.testkit.startOn
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.time.Duration.Companion.seconds

/**
 * Transfer progress over a real HTTP/2 machine on the fake network, in virtual time: the counters the loop writes, and the callback
 * told once at the end of each pass in which the transfer moved, and once when it is over.
 */
class Http2TransferProgressTest {
    private val memory = BufferFactory.managed()
    private val clock = VirtualClock()
    private val transport = VirtualTransport(clock, memory)
    private val h2 = Http2Session(H2Settings.Default, com.ditchoom.http.Scheme.Http, memory)
    private val session = Session(h2, Replaying.Off)
    private val log = ArrayList<String>()

    /** One call whose content and events are counted. */
    private inner class Exchanged(
        val head: RequestHead,
        content: MessageContent,
    ) : Op() {
        val progress = ExchangeProgress(session)
        val recorded = Recorded(log, "x")
        private val counted = progress.content(head, content, com.ditchoom.http.UploadCount.ByMachine)

        override fun run(now: Nanos) {
            val _ = h2.client.send(head, counted, progress.events(recorded), progress.uploadMeter)
        }

        override fun settled(outcome: OpResult) = Unit

        override fun ended(end: com.ditchoom.outcome.Failure) = Unit

        override fun save(into: CallBuilder) = Unit
    }

    /** A call not yet submitted, so a callback can be set before its first pass. */
    private fun prepare(
        head: RequestHead,
        content: MessageContent = MessageContent.None,
    ): Exchanged = Exchanged(head, content)

    private fun submit(call: Exchanged): Exchanged {
        var placed = Seq(-1)
        session.reserve(call, { error("full") }, { error("ended") }) { placed = it }.let { }
        val _ = session.submit(placed)
        return call
    }

    private fun begin(
        head: RequestHead,
        content: MessageContent = MessageContent.None,
    ): Exchanged = submit(prepare(head, content))

    private fun linkUp(hello: ByteArray = serverHello): MachineHarness {
        session.startOn(transport)
        val link = transport.open()
        transport.advance(1_000)
        link.feed(buffer(hello))
        transport.advance(1_000)
        return link
    }

    /** What the callback saw, one line per call. */
    private fun watch(
        progress: TransferProgress,
        calls: MutableList<String>,
    ) = progress.onChange(
        TransferChange { p ->
            calls += "${p.received.inWholeBytes}/${p.sent.inWholeBytes} ${p.total} ${p.pending} ${describe(p.state)}"
        },
    )

    private fun describe(state: TransferState): String =
        when (state) {
            TransferState.Moving -> "moving"
            is TransferState.Over -> "over(${state.end})"
        }

    private fun get(path: String) = request(Method.Get, path, "host" to "example.test")

    @Test
    fun aDownloadOfKnownSizeCallsOncePerPassThatMovedAndOnceAtTheEnd() {
        val call = begin(get("/big"))
        val calls = ArrayList<String>()
        watch(call.progress.download, calls)
        val link = linkUp()
        link.feed(buffer(headers(1, 0, status200, literal("content-length", "10"))))
        assertEquals(emptyList(), calls, "a head moves no bytes")
        assertEquals(TransferTotal.Known(10.bytes), call.progress.download.total)
        link.feed(buffer(data(1, "abcd")))
        assertEquals(listOf("4/0 Known(10 B) Known(6 B) moving"), calls)
        link.feed(buffer(data(1, "efghij", END_STREAM)))
        assertEquals(
            listOf("4/0 Known(10 B) Known(6 B) moving", "10/0 Known(10 B) Known(0 B) over(${End.PeerFinished})"),
            calls,
        )
        assertEquals(TransferCallback.Done, call.progress.download.callback)
        // Nothing after the end calls again.
        transport.advance(10_000_000_000)
        link.feed(buffer(ascii("")))
        assertEquals(2, calls.size)
    }

    @Test
    fun aDownloadWithoutALengthHasAnUnknownTotalAndStillCounts() {
        val call = begin(get("/stream"))
        val calls = ArrayList<String>()
        watch(call.progress.download, calls)
        val link = linkUp()
        link.feed(buffer(headers(1, 0, status200)))
        link.feed(buffer(data(1, "abc")))
        link.feed(buffer(data(1, "de", END_STREAM)))
        assertEquals(
            listOf("3/0 Unknown Unknown moving", "5/0 Unknown Unknown over(${End.PeerFinished})"),
            calls,
        )
    }

    @Test
    fun aDownloadThatStallsCallsNothingAndResumesWithTheNextPassThatMoved() {
        val call = begin(get("/slow"))
        val calls = ArrayList<String>()
        watch(call.progress.download, calls)
        val link = linkUp()
        link.feed(buffer(headers(1, 0, status200, literal("content-length", "6"))))
        link.feed(buffer(data(1, "ab")))
        assertEquals(1, calls.size)
        // A long stall: time passes, the machine's own timers may run passes, none of them moved this transfer.
        repeat(5) { transport.advance(2.seconds.inWholeNanoseconds) }
        assertEquals(1, calls.size, "$calls")
        assertEquals(2L, call.progress.download.received.inWholeBytes)
        link.feed(buffer(data(1, "cdef", END_STREAM)))
        assertEquals(2, calls.size, "$calls")
        assertEquals("6/0 Known(6 B) Known(0 B) over(${End.PeerFinished})", calls.last())
    }

    @Test
    fun aResetMidwayCallsOnceWithTheEndAndKeepsTheCountersThatCame() {
        val call = begin(get("/cut"))
        val calls = ArrayList<String>()
        watch(call.progress.download, calls)
        val link = linkUp()
        link.feed(buffer(headers(1, 0, status200, literal("content-length", "100"))))
        link.feed(buffer(data(1, "0123456789")))
        link.feed(buffer(frame(RST_STREAM, 0, 1, int32(8))))
        assertEquals(2, calls.size, "$calls")
        assertEquals("10/0 Known(100 B) Known(90 B) over(${End.PeerReset(H2Code.Cancel)})", calls.last())
        val state = call.progress.download.state
        assertIs<TransferState.Over>(state)
        assertEquals(10L, call.progress.download.received.inWholeBytes)
    }

    @Test
    fun aCallbackThatThrowsEndsTheCallbackNotTheTransfer() {
        val call = begin(get("/throws"))
        var seen = 0
        call.progress.download.onChange(
            TransferChange {
                seen++
                error("the app's bug")
            },
        )
        val link = linkUp()
        link.feed(buffer(headers(1, 0, status200, literal("content-length", "6"))))
        link.feed(buffer(data(1, "abc")))
        assertEquals(1, seen)
        assertIs<TransferCallback.Threw>(call.progress.download.callback)
        link.feed(buffer(data(1, "def", END_STREAM)))
        assertEquals(1, seen, "a callback that threw is never called again")
        assertEquals(6L, call.progress.download.received.inWholeBytes)
        assertEquals(End.PeerFinished, call.recorded.end)
    }

    @Test
    fun anUploadCountsWhatTheConnectionTookAndEndsWhenItsContentDoes() {
        val call =
            begin(
                request(Method.Post, "/up", "host" to "example.test", "content-length" to "9"),
                Scripted(listOf("abc", "def", "ghi")),
            )
        val calls = ArrayList<String>()
        watch(call.progress.upload, calls)
        val link = linkUp()
        link.feed(buffer(headers(1, 0, status200, literal("content-length", "0"))))
        assertEquals(1, calls.size, "$calls")
        assertEquals("0/9 Known(9 B) Known(0 B) over(${End.WeFinished})", calls.single())
        assertEquals(Acked.NotTracked, call.progress.upload.acked)
    }

    @Test
    fun anUploadHeldBackByTheWindowMovesWhenTheWindowOpens() {
        // The server's stream window is 5 octets: the pieces wait for credit, and the count follows what the connection took.
        val link = linkUp(settings(4 to 5L) + settingsAck)
        val call =
            prepare(
                request(Method.Post, "/up", "host" to "example.test", "content-length" to "9"),
                Scripted(listOf("abc", "def", "ghi")),
            )
        val calls = ArrayList<String>()
        watch(call.progress.upload, calls)
        submit(call)
        transport.advance(1_000)
        // Queued, then sent: abc went into a DATA frame (3), def only 2 of its 3 (the window is 5); ghi and the rest are still queued.
        assertEquals(listOf("0/5 Known(9 B) Known(4 B) moving"), calls)
        // Nothing moves while the window is shut: no pass moved the transfer, so no call.
        transport.advance(5_000_000_000)
        assertEquals(1, calls.size, "$calls")
        link.feed(buffer(frame(WINDOW_UPDATE, 0, 1, int32(1))))
        assertEquals("0/6 Known(9 B) Known(3 B) moving", calls.last())
        link.feed(buffer(frame(WINDOW_UPDATE, 0, 1, int32(10))))
        assertEquals("0/9 Known(9 B) Known(0 B) over(${End.WeFinished})", calls.last())
        assertEquals(3, calls.size, "$calls")
        assertEquals(TransferCallback.Done, call.progress.upload.callback)
    }
}
