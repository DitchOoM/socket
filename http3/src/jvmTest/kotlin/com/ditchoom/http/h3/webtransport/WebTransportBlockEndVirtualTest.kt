@file:OptIn(InternalSocketApi::class, InternalIoApi::class)

package com.ditchoom.http.h3.webtransport

import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.WriteBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.codec.Codec
import com.ditchoom.buffer.codec.DecodeContext
import com.ditchoom.buffer.codec.EncodeContext
import com.ditchoom.buffer.codec.WireSize
import com.ditchoom.http.Authority
import com.ditchoom.http.Status
import com.ditchoom.http.h3.Http3Alpn
import com.ditchoom.http.h3.InThePairsSteps
import com.ditchoom.http.h3.client.forHttp3Client
import com.ditchoom.http.h3.client.forHttp3Server
import com.ditchoom.http.h3.client.overHttp3
import com.ditchoom.http.h3.h3Head
import com.ditchoom.http.h3.server.Http3ServerOptions
import com.ditchoom.http.h3.server.serveHttp3
import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.queue
import com.ditchoom.io.read
import com.ditchoom.io.readEach
import com.ditchoom.io.write
import com.ditchoom.outcome.End
import com.ditchoom.outcome.Failure
import com.ditchoom.outcome.getOrElse
import com.ditchoom.quic.IdleTimeout
import com.ditchoom.quic.IncomingStreams
import com.ditchoom.quic.PmtuDiscovery
import com.ditchoom.quic.QuicClientOptions
import com.ditchoom.quic.quiche.core.edge.VirtualPair
import com.ditchoom.quic.quiche.core.edge.public
import com.ditchoom.quic.tuning.FlowControl
import com.ditchoom.transport.InternalSocketApi
import com.ditchoom.transport.tls.CertificateCheck
import com.ditchoom.webtransport.WebTransportStream
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.yield
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.test.fail
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * What the opener of a stream hears once the block that took it returned, over real quiche on a virtual clock: the orders are forced by the
 * pair, never raced. The answer comes whole with its end, whatever the opener had not finished and however late it reads.
 */
class WebTransportBlockEndVirtualTest {
    private val options =
        QuicClientOptions.Default
            .withApplicationProtocols(listOf(Http3Alpn))
            .withCertificateCheck(CertificateCheck.Skipped)
            .withIdleTimeout((IdleTimeout.After.of(120.seconds) as IdleTimeout.After.Made.Ok).timeout)
            .withPmtuDiscovery(PmtuDiscovery.Off)
            .withIncomingStreams(IncomingStreams.Accept())
            .withFlowControl(FlowControl.Default.withInitialMaxStreamDataBidiLocal(WINDOW.bytes))

    private class Filler(
        private val size: Int,
    ) : Codec<Int> {
        override val wireSize: WireSize = WireSize.exact(size.bytes)

        override fun encode(
            buffer: WriteBuffer,
            value: Int,
            context: EncodeContext,
        ) {
            repeat(size) { buffer.writeByte(value.toByte()) }
        }

        override fun decode(
            buffer: ReadBuffer,
            context: DecodeContext,
        ): Int = throw UnsupportedOperationException()
    }

    /** What the opener heard: its finish, the bytes read, and how the reads ended. */
    private class Heard {
        val finish = CompletableDeferred<Failure?>()
        var bytes = 0L
        val end = CompletableDeferred<Failure>()
    }

    /** One stream the client opens and writes four bytes on; [served] is the server's block, and [opener] goes on with the client's side. */
    private fun run(
        served: suspend (WebTransportStream) -> Unit,
        opener: suspend CoroutineScope.(WebTransportStream, Heard) -> Unit,
        steps: suspend (VirtualPair, CompletableDeferred<Unit>, Heard) -> Unit,
    ) = VirtualPair.with(
        options.forHttp3Client(WebTransportTransport.On),
        oneWay = 5.milliseconds,
        serverOptions = { it.forHttp3Server(WebTransportTransport.On) },
    ) { pair ->
        val accepted = async { pair.accept() }
        pair.runUntil(within = 60.seconds) { accepted.isCompleted }
        val server = accepted.await().public()
        val client = pair.client.connection.public()
        val returned = CompletableDeferred<Unit>()
        val heard = Heard()
        val serving =
            launch {
                server.serveHttp3(
                    InThePairsSteps,
                    options = Http3ServerOptions.Default.withWebTransport(WebTransportUse.On()),
                    onWebTransport = { offer ->
                        offer.accept {
                            acceptEach {
                                served(it)
                                returned.complete(Unit)
                            }
                        }
                    },
                    onRequest = { respond(h3Head(Status.NotFound)) },
                )
            }
        val clientRun =
            launch {
                client.overHttp3(webTransport = WebTransportUse.On()) {
                    withSession(WebTransportRequest(Authority("localhost"), "/wt")) {
                        val stream = open().getOrElse { fail("no stream: $it") }
                        stream.send.write(7, Filler(4)).fold({ }, { error("$it") })
                        opener(stream, heard)
                        awaitEnd()
                    }
                }
            }
        try {
            steps(pair, returned, heard)
        } finally {
            clientRun.cancel()
            serving.cancel()
            endBoth(pair, client, server)
        }
    }

    private suspend fun WebTransportStream.readToEnd(heard: Heard) {
        heard.end.complete(receive.readEach { heard.bytes += remaining.also { skip() } })
    }

    /**
     * The block reads what it needs, answers and returns: the peer's direction, not read to its end, is stopped (`H3_NO_ERROR`). Told before the
     * opener finished: its own finish answers that stop; the answer it reads is whole, with a clean end, read before the refused finish or after.
     */
    @Test
    fun anAnswerIsReadWholeWithItsEndWhenTheBlockReturnedBeforeTheOpenerFinished() {
        for (readFirst in listOf(true, false)) {
            val stopped = CompletableDeferred<Unit>()
            run(
                served = {
                    it.receive.read(atLeast = 4) { skip() }.fold({ }, { why -> error("$why") })
                    it.send.write(8, Filler(4)).fold({ }, { why -> error("$why") })
                    it.send.closeWrite().fold({ }, { why -> error("$why") })
                },
                opener = { stream, heard ->
                    stopped.await()
                    if (readFirst) stream.readToEnd(heard)
                    heard.finish.complete(stream.send.closeWrite().fold({ null }, { it }))
                    if (!readFirst) stream.readToEnd(heard)
                },
            ) { pair, returned, heard ->
                pair.runUntil(within = 30.seconds) { returned.isCompleted }
                // Everything the server's end of the stream sends has arrived: the answer, its FIN, and the stop.
                pair.runFor(1.seconds)
                stopped.complete(Unit)
                pair.runUntil(within = 30.seconds) { heard.end.isCompleted && heard.finish.isCompleted }
                val what = "read before the finish: $readFirst"
                assertEquals(4L, heard.bytes, what)
                assertEquals<Failure>(End.PeerFinished, heard.end.await(), what)
                assertIs<End.PeerReset>(heard.finish.await(), what)
            }
        }
    }

    /** The block wrote more than the peer's window and the stream's queue take, and returned: the peer that reads on later reads all of it. */
    @Test
    fun aPeerThatReadsLaterReadsAllThatTheBlockLeftOwed() {
        var written = 0L
        var owedAtReturn = 0L
        val goOn = CompletableDeferred<Unit>()
        run(
            served = {
                it.receive.read(atLeast = 4) { skip() }.fold({ }, { why -> error("$why") })
                val some = Filler(8_000)
                while (written < WINDOW + 65_536 + 2 * 16_384) {
                    it.send.queue(1, some).fold({ written += 8_000 }, { why -> error("$why") })
                    yield()
                }
                owedAtReturn = it.send.scopedSends.owedBytes()
            },
            opener = { stream, heard ->
                goOn.await()
                stream.readToEnd(heard)
            },
        ) { pair, returned, heard ->
            pair.runUntil(within = 60.seconds) { returned.isCompleted }
            pair.runFor(2.seconds)
            assertTrue(owedAtReturn > 0, "nothing was owed when the block returned, so the test shows nothing")
            goOn.complete(Unit)
            pair.runUntil(within = 60.seconds) { heard.end.isCompleted }
            assertEquals<Failure>(End.PeerFinished, heard.end.await())
            assertEquals(written, heard.bytes)
        }
    }

    private companion object {
        const val WINDOW = 16_384
    }
}
