@file:OptIn(
    com.ditchoom.sansio.ExperimentalSansIoApi::class,
    com.ditchoom.sansio.InternalSansIoApi::class,
    com.ditchoom.http.ExperimentalHttpApi::class,
)

package com.ditchoom.http.h1

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.managed
import com.ditchoom.http.ExchangeProgress
import com.ditchoom.http.MessageContent
import com.ditchoom.http.Method
import com.ditchoom.http.RequestHead
import com.ditchoom.http.ResponseEvents
import com.ditchoom.http.h1.testkit.requestHead
import com.ditchoom.outcome.End
import com.ditchoom.outcome.Failure
import com.ditchoom.sansio.CallBuilder
import com.ditchoom.sansio.Limits
import com.ditchoom.sansio.LinkAttempt
import com.ditchoom.sansio.Machine
import com.ditchoom.sansio.MachineFactory
import com.ditchoom.sansio.Nanos
import com.ditchoom.sansio.Op
import com.ditchoom.sansio.OpResult
import com.ditchoom.sansio.Reconnect
import com.ditchoom.sansio.Seq
import com.ditchoom.sansio.Session
import com.ditchoom.sansio.TransferChange
import com.ditchoom.sansio.TransferProgress
import com.ditchoom.sansio.testkit.VirtualClock
import com.ditchoom.sansio.testkit.VirtualTransport
import com.ditchoom.sansio.testkit.startOn
import kotlin.test.Test
import kotlin.test.assertEquals

/** Transfer progress over the HTTP/1.1 machine on the fake network: the same wrapper as HTTP/2, the same words. */
class Http1TransferProgressTest {
    private val memory = BufferFactory.managed()
    private val transport = VirtualTransport(VirtualClock(), memory)
    private lateinit var client: H1Client
    private val session =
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

    private inner class Call(
        val head: RequestHead,
        content: MessageContent,
    ) : Op() {
        val progress = ExchangeProgress(session)
        private val counted = progress.content(head, content)
        private val nothing =
            object : ResponseEvents<ReceivedResponse> {
                override fun head(response: ReceivedResponse) = Unit

                override fun piece(content: com.ditchoom.buffer.pool.ByteSegments) = content.close()

                override fun ended(
                    end: End,
                    trailers: com.ditchoom.sansio.Fields,
                ) = Unit
            }

        override fun run(now: Nanos) {
            client.send(head, counted, progress.events(nothing)).let { }
        }

        override fun settled(outcome: OpResult) = Unit

        override fun ended(end: Failure) = Unit

        override fun save(into: CallBuilder) = Unit
    }

    private fun watch(
        p: TransferProgress,
        calls: MutableList<String>,
    ) = p.onChange(TransferChange { calls += "${it.received.inWholeBytes}/${it.sent.inWholeBytes} ${it.total} ${it.state}" })

    private fun submit(call: Call) {
        var place = Seq(-1)
        session.reserve(call, { error("full") }, { error("ended") }) { place = it }.let { }
        session.submit(place).let { }
    }

    @Test
    fun aDownloadWithALengthCountsPerPassAndEndsOnce() {
        session.startOn(transport)
        val link = transport.open()
        val call = Call(requestHead(Method.Get, "/x", "host" to "example.test"), MessageContent.None)
        val calls = ArrayList<String>()
        watch(call.progress.download, calls)
        submit(call)
        transport.advance(1_000)
        link.feed("HTTP/1.1 200 OK\r\ncontent-length: 11\r\n\r\nhel")
        link.feed("lo world")
        assertEquals(2, calls.size, "$calls")
        assertEquals("3/0 Known(11 B) Moving", calls[0])
        assertEquals("11/0 Known(11 B) Over(Failure/End/ByPeer/PeerFinished)", calls[1])
    }

    @Test
    fun aChunkedDownloadHasNoTotal() {
        session.startOn(transport)
        val link = transport.open()
        val call = Call(requestHead(Method.Get, "/x", "host" to "example.test"), MessageContent.None)
        val calls = ArrayList<String>()
        watch(call.progress.download, calls)
        submit(call)
        transport.advance(1_000)
        link.feed("HTTP/1.1 200 OK\r\ntransfer-encoding: chunked\r\n\r\n3\r\nabc\r\n")
        link.feed("0\r\n\r\n")
        assertEquals("3/0 Unknown Moving", calls.first())
        assertEquals(2, calls.size, "$calls")
        assertEquals(3L, call.progress.download.received.inWholeBytes)
    }

    @Test
    fun anUploadCountsTheBytesTheConnectionTook() {
        session.startOn(transport)
        val link = transport.open()
        val call =
            Call(
                requestHead(Method.Post, "/up", "host" to "example.test", "content-length" to "6"),
                PiecesContent(memory, listOf("abc".encodeToByteArray(), "def".encodeToByteArray())),
            )
        val calls = ArrayList<String>()
        watch(call.progress.upload, calls)
        submit(call)
        transport.advance(1_000)
        assertEquals(1, calls.size, "$calls")
        assertEquals("0/6 Known(6 B) Over(Failure/End/ByUs/WeFinished)", calls.single())
        assertEquals(6.bytes, call.progress.upload.sent)
        link.finish()
    }

    // An error status stops the request content (RFC 9112 section 9.5): the upload's count stays where the content stopped, and it ends with the response.
    @Test
    fun anUploadStoppedByAnErrorAnswerCountsOnlyWhatWentOut() {
        session.startOn(transport)
        val link = transport.open()
        val call =
            Call(
                requestHead(Method.Post, "/up", "host" to "example.test", "content-length" to "9"),
                PiecesContent(
                    memory,
                    listOf("abc".encodeToByteArray(), "def".encodeToByteArray(), "ghi".encodeToByteArray()),
                    cancelAfter = 1,
                ),
            )
        val calls = ArrayList<String>()
        watch(call.progress.upload, calls)
        submit(call)
        transport.advance(1_000)
        assertEquals(3.bytes, call.progress.upload.sent, "the first piece is out: $calls")
        link.feed("HTTP/1.1 413 Payload Too Large\r\ncontent-length: 0\r\n\r\n")
        assertEquals(3.bytes, call.progress.upload.sent, "nothing more is counted once the answer stopped the content: $calls")
        link.finish()
    }
}
