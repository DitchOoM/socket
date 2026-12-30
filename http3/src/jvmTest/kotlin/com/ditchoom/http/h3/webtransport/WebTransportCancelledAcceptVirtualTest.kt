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
import com.ditchoom.http.h3.Http3ErrorCode
import com.ditchoom.http.h3.client.forHttp3Client
import com.ditchoom.http.h3.client.forHttp3Server
import com.ditchoom.http.h3.client.overHttp3
import com.ditchoom.http.h3.h3Head
import com.ditchoom.http.h3.server.Http3ServerOptions
import com.ditchoom.http.h3.server.serveHttp3
import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.StreamOpen
import com.ditchoom.io.queue
import com.ditchoom.io.readEach
import com.ditchoom.io.write
import com.ditchoom.outcome.End
import com.ditchoom.outcome.EndCode
import com.ditchoom.outcome.Failure
import com.ditchoom.outcome.RawCode
import com.ditchoom.quic.IdleTimeout
import com.ditchoom.quic.IncomingStreams
import com.ditchoom.quic.PmtuDiscovery
import com.ditchoom.quic.QuicClientOptions
import com.ditchoom.quic.quiche.core.edge.VirtualPair
import com.ditchoom.quic.quiche.core.edge.public
import com.ditchoom.quic.trust.QuicCertificateCheck
import com.ditchoom.quic.tuning.FlowControl
import com.ditchoom.transport.InternalSocketApi
import com.ditchoom.webtransport.WebTransportSession
import com.ditchoom.webtransport.WebTransportStream
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.Runnable
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.launch
import kotlinx.coroutines.yield
import java.util.concurrent.ConcurrentLinkedQueue
import kotlin.coroutines.CoroutineContext
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * An accept that is cancelled, over real quiche on a virtual clock. The acceptor runs on a dispatcher that takes one step when the test says so,
 * so the cancel comes exactly between two of its steps.
 */
class WebTransportCancelledAcceptVirtualTest {
    private val options =
        QuicClientOptions.Default
            .withApplicationProtocols(listOf(Http3Alpn))
            .withCertificateCheck(QuicCertificateCheck.Skipped)
            .withIdleTimeout((IdleTimeout.After.of(120.seconds) as IdleTimeout.After.Made.Ok).timeout)
            .withPmtuDiscovery(PmtuDiscovery.Off)
            .withIncomingStreams(IncomingStreams.Accept())
            .withFlowControl(FlowControl.Default.withInitialMaxStreamDataBidiLocal(WINDOW.bytes))

    /** Runs nothing until it is told. */
    private class ByHand : CoroutineDispatcher() {
        private val steps = ConcurrentLinkedQueue<Runnable>()

        val waiting: Int get() = steps.size

        override fun dispatch(
            context: CoroutineContext,
            block: Runnable,
        ) {
            steps += block
        }

        fun step() = steps.remove().run()

        fun all() {
            while (steps.isNotEmpty()) step()
        }
    }

    /** The server's session and the client's, and a way to open a stream the server hears of. */
    private class Rig(
        val pair: VirtualPair,
        val scope: CoroutineScope,
        val server: WebTransportSession,
        val client: WebTransportSession,
    ) {
        val lane = ByHand()
        private val accepts = ArrayList<Job>()

        fun accepting(each: suspend (WebTransportStream) -> Unit = { }): Job =
            scope.launch(lane) { server.acceptEach { each(it.stream()) } }.also { accepts += it }

        /** Also after a failed test: an accept that still waits would keep the pair's scope open. */
        fun end() {
            accepts.forEach { it.cancel() }
            lane.all()
        }

        /** One stream, and how its answer ended for the client, which happens once the server let go of it. */
        fun opened(): CompletableDeferred<Failure> = CompletableDeferred<Failure>().also { opened(it) { } }

        /** As [opened], reading from [whenToRead] on; [heard] counts what it read. */
        fun openedLate(whenToRead: CompletableDeferred<Unit>): CompletableDeferred<Failure> =
            CompletableDeferred<Failure>().also { opened(it) { whenToRead.await() } }

        /** The bytes the client read of every answer. */
        var heard = 0L
            private set

        private fun opened(
            end: CompletableDeferred<Failure>,
            before: suspend () -> Unit,
        ) {
            scope.launch {
                val stream = assertIs<StreamOpen.Opened<WebTransportStream>>(client.open()).stream
                stream.send.closeWrite().fold({ }, { error("$it") })
                before()
                end.complete(stream.receive.readEach { heard += remaining.also { skip() } })
            }
        }

        private suspend fun com.ditchoom.io.Arrival<WebTransportStream>.stream() =
            when (this) {
                is com.ditchoom.io.Arrival.Confirmed -> stream
                is com.ditchoom.io.Arrival.Early -> confirmed().fold({ it }, { error("$it") })
            }
    }

    private fun run(test: suspend Rig.() -> Unit) =
        VirtualPair.with(
            options.forHttp3Client(WebTransportTransport.On),
            oneWay = 5.milliseconds,
            serverOptions = { it.forHttp3Server(WebTransportTransport.On) },
        ) { pair ->
            val accepted = async { pair.accept() }
            pair.runUntil(within = 60.seconds) { accepted.isCompleted }
            val server = accepted.await().public()
            val client = pair.client.connection.public()
            val ofServer = CompletableDeferred<WebTransportSession>()
            val ofClient = CompletableDeferred<WebTransportSession>()
            val over = CompletableDeferred<Unit>()
            val serving =
                launch {
                    server.serveHttp3(
                        options = Http3ServerOptions.Default.withWebTransport(WebTransportUse.On()),
                        onWebTransport = { offer ->
                            offer.accept {
                                ofServer.complete(this)
                                over.await()
                            }
                        },
                        onRequest = { respond(h3Head(Status.NotFound)) },
                    )
                }
            val clientRun =
                launch {
                    client.overHttp3(webTransport = WebTransportUse.On()) {
                        withSession(WebTransportRequest(Authority("localhost"), "/wt")) {
                            ofClient.complete(this)
                            over.await()
                        }
                    }
                }
            try {
                pair.runUntil(within = 30.seconds) { ofServer.isCompleted && ofClient.isCompleted }
                val rig = Rig(pair, this, ofServer.await(), ofClient.await())
                try {
                    rig.test()
                } finally {
                    rig.end()
                }
            } finally {
                over.complete(Unit)
                clientRun.cancel()
                serving.cancel()
                endBoth(pair, client, server)
            }
        }

    @Test
    fun aStreamThatWokeACancelledAcceptIsTheNextAccepts() =
        run {
            val first = accepting()
            pair.runUntil(within = 1.seconds) { lane.waiting == 1 }
            lane.all()
            opened()
            pair.runUntil(within = 30.seconds) { lane.waiting == 1 }
            first.cancel()
            lane.all()
            var seen = 0
            accepting { seen++ }
            pair.runUntil(within = 1.seconds) { lane.waiting == 1 }
            lane.all()
            assertEquals(1, seen, "the stream was lost with the accept that was cancelled")
        }

    /**
     * The accept took the stream and was cancelled before the stream's block had its first turn: the stream is let go of, not held to the
     * session's end, and by a reset. A finish would tell the peer that this empty answer is the whole one.
     */
    @Test
    fun aStreamWhoseBlockWasCancelledBeforeItsFirstTurnIsReset() =
        run {
            val first = accepting { awaitCancellation() }
            pair.runUntil(within = 1.seconds) { lane.waiting == 1 }
            lane.all()
            val answer = opened()
            pair.runUntil(within = 30.seconds) { lane.waiting == 1 }
            // The acceptor's own step: it takes the stream and starts its block, which waits for its turn.
            lane.step()
            first.cancel()
            lane.all()
            pair.runUntil(within = 30.seconds) { answer.isCompleted }
            assertReset(Http3ErrorCode.REQUEST_CANCELLED, answer.await())
        }

    /** The block wrote half an answer and was cancelled: the peer reads no end that says it has all of it. */
    @Test
    fun aStreamWhoseBlockWasCancelledInTheMiddleIsReset() =
        run {
            var wrote = false
            val accept =
                accepting {
                    it.send.write { writeInt(7) }.fold({ }, { why -> error("$why") })
                    wrote = true
                    awaitCancellation()
                }
            val answer = opened()
            pair.runUntil(within = 30.seconds) { lane.all().let { wrote } }
            accept.cancel()
            pair.runUntil(within = 30.seconds) { lane.all().let { answer.isCompleted } }
            assertReset(Http3ErrorCode.REQUEST_CANCELLED, answer.await())
        }

    /** The block threw: its stream is reset, and what it threw is the accept's. */
    @Test
    fun aStreamWhoseBlockThrewIsReset() =
        run {
            val thrown = CompletableDeferred<Throwable>()
            scope.launch(lane) {
                try {
                    server.acceptEach { throw IllegalStateException("the app's own") }
                } catch (why: IllegalStateException) {
                    thrown.complete(why)
                }
            }
            val answer = opened()
            pair.runUntil(within = 30.seconds) { lane.all().let { answer.isCompleted && thrown.isCompleted } }
            assertReset(Http3ErrorCode.INTERNAL_ERROR, answer.await())
        }

    /** The block finished its answer itself and was cancelled after: the peer has the whole answer, and its end stays. */
    @Test
    fun anAnswerTheBlockFinishedKeepsItsEndWhenTheBlockIsCancelledAfter() =
        run {
            var finished = false
            val accept =
                accepting {
                    it.send.write { writeInt(7) }.fold({ }, { why -> error("$why") })
                    it.send.closeWrite().fold({ }, { why -> error("$why") })
                    finished = true
                    awaitCancellation()
                }
            val answer = opened()
            pair.runUntil(within = 30.seconds) { lane.all().let { finished } }
            accept.cancel()
            pair.runUntil(within = 30.seconds) { lane.all().let { answer.isCompleted } }
            assertEquals<Failure>(End.PeerFinished, answer.await())
        }

    /**
     * The block wrote its answer and waits in closeWrite, because the peer has not read yet, when it is cancelled. The answer was given whole: the
     * peer reads all of it and its end. [write] writes it, more than the peer's window; [waiting] is where the block's finish waits.
     */
    private fun aFinishThatWaitsIsKept(
        write: suspend WebTransportStream.() -> Long,
        waiting: (WebTransportStream) -> String,
        expected: String,
    ) = run {
        val read = CompletableDeferred<Unit>()
        var wrote = 0L
        var stood = ""
        var left: Throwable? = null
        val accept =
            accepting {
                wrote = it.write()
                launchedBeside { stood = waiting(it) }
                try {
                    it.send.closeWrite()
                } catch (cancelled: CancellationException) {
                    left = cancelled
                    throw cancelled
                }
            }
        val answer = openedLate(read)
        pair.runUntil(within = 30.seconds) { lane.all().let { stood.isNotEmpty() } }
        pair.runFor(1.seconds)
        lane.all()
        accept.cancel()
        lane.all()
        assertIs<CancellationException>(left, "the finish did not wait, so the test shows nothing")
        assertEquals(expected, stood)
        pair.runFor(1.seconds)
        read.complete(Unit)
        pair.runUntil(within = 30.seconds) { lane.all().let { answer.isCompleted } }
        assertEquals<Failure>(End.PeerFinished, answer.await(), "the answer the block was finishing was cut")
        assertEquals(wrote, heard)
    }

    /** Runs [look] once the calling block waits. */
    private suspend fun launchedBeside(look: () -> Unit) {
        CoroutineScope(currentCoroutineContext()).launch { look() }
    }

    @Test
    fun anAnswerWhoseFinishWaitsForThePeerIsNotCutByACancel() =
        aFinishThatWaitsIsKept(
            write = {
                repeat(5) { send.write { repeat(1_000) { writeInt(it) } }.fold({ }, { why -> error("$why") }) }
                20_000L
            },
            waiting = { if (it.send.scopedSends.owedBytes() == 0L) "in QUIC" else "in the stream's own sends" },
            expected = "in QUIC",
        )

    /** The finish waits behind messages that are still queued, so QUIC was not asked for it yet. */
    @Test
    fun anAnswerWhoseFinishWaitsBehindOwedWritesIsNotCutByACancel() =
        aFinishThatWaitsIsKept(
            write = {
                var written = 0L
                while (written < WINDOW + 65_536 + 2 * 16_384) {
                    send.queue(1, Filler).fold({ written += Filler.SIZE }, { why -> error("$why") })
                    yield()
                }
                written
            },
            waiting = { if (it.send.scopedSends.owedBytes() == 0L) "in QUIC" else "in the stream's own sends" },
            expected = "in the stream's own sends",
        )

    /** The block wrote more than the peer's window, asked for no end and was cancelled: the peer reads what was written, then a reset. */
    @Test
    fun whatACancelledBlockWroteArrivesBeforeItsReset() =
        run {
            val read = CompletableDeferred<Unit>()
            var wrote = false
            val accept =
                accepting {
                    repeat(5) { _ -> it.send.write { repeat(1_000) { writeInt(it) } }.fold({ }, { why -> error("$why") }) }
                    wrote = true
                    awaitCancellation()
                }
            val answer = openedLate(read)
            pair.runUntil(within = 30.seconds) { lane.all().let { wrote } }
            pair.runFor(1.seconds)
            accept.cancel()
            lane.all()
            pair.runFor(1.seconds)
            read.complete(Unit)
            pair.runUntil(within = 30.seconds) { lane.all().let { answer.isCompleted } }
            assertReset(Http3ErrorCode.REQUEST_CANCELLED, answer.await())
            assertEquals(20_000L, heard)
        }

    /** The block threw while a finish of it waited: it had asked for the end, so the peer gets the whole answer. */
    @Test
    fun aThrowLeavesAnAnswerWhoseFinishWaitsWhole() =
        run {
            val read = CompletableDeferred<Unit>()
            val goOn = CompletableDeferred<Unit>()
            var finishing = false
            scope.launch(lane) {
                try {
                    server.acceptEach { arrival ->
                        val stream = (arrival as com.ditchoom.io.Arrival.Confirmed).stream
                        repeat(5) { stream.send.write { repeat(1_000) { writeInt(it) } }.fold({ }, { why -> error("$why") }) }
                        coroutineScope {
                            launch {
                                finishing = true
                                stream.send.closeWrite()
                            }
                            goOn.await()
                            throw IllegalStateException("the app's own")
                        }
                    }
                } catch (_: IllegalStateException) {
                }
            }
            val answer = openedLate(read)
            pair.runUntil(within = 30.seconds) { lane.all().let { finishing } }
            pair.runFor(1.seconds)
            goOn.complete(Unit)
            lane.all()
            pair.runFor(1.seconds)
            read.complete(Unit)
            pair.runUntil(within = 30.seconds) { lane.all().let { answer.isCompleted } }
            assertIs<End.PeerFinished>(answer.await(), "a throw took back an answer its block had finished")
            assertEquals(20_000L, heard)
        }

    /** A codec value of [SIZE] bytes. */
    private object Filler : Codec<Int> {
        const val SIZE = 8_000

        override val wireSize: WireSize = WireSize.exact(SIZE.bytes)

        override fun encode(
            buffer: WriteBuffer,
            value: Int,
            context: EncodeContext,
        ) {
            repeat(SIZE) { buffer.writeByte(value.toByte()) }
        }

        override fun decode(
            buffer: ReadBuffer,
            context: DecodeContext,
        ): Int = throw UnsupportedOperationException()
    }

    private companion object {
        /** What the opener of a stream lets its peer send before it reads. */
        const val WINDOW = 16_384
    }

    private fun assertReset(
        code: Long,
        answer: Failure,
    ) = assertEquals<EndCode>(RawCode(code), assertIs<End.PeerReset>(answer, "the peer took a cut answer for a whole one").code)
}
