@file:OptIn(InternalIoApi::class, com.ditchoom.sansio.ExperimentalSansIoApi::class)

package com.ditchoom.http.h3

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.ByteCount
import com.ditchoom.buffer.KiB
import com.ditchoom.buffer.MiB
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.deterministic
import com.ditchoom.buffer.pool.ByteSegments
import com.ditchoom.http.CallEvents
import com.ditchoom.http.FieldList
import com.ditchoom.http.HttpVersion
import com.ditchoom.http.MessageContent
import com.ditchoom.http.Method
import com.ditchoom.http.ReceivedHead
import com.ditchoom.http.RequestHead
import com.ditchoom.http.RequestTarget
import com.ditchoom.http.Scheme
import com.ditchoom.http.Status
import com.ditchoom.http.h3.client.Http3Connection
import com.ditchoom.http.h3.client.Http3Lane
import com.ditchoom.http.h3.client.overHttp3
import com.ditchoom.http.h3.server.serveHttp3
import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.write
import com.ditchoom.outcome.End
import com.ditchoom.outcome.EndCode
import com.ditchoom.outcome.Failure
import com.ditchoom.quic.IdleTimeout
import com.ditchoom.quic.IncomingStreams
import com.ditchoom.quic.PmtuDiscovery
import com.ditchoom.quic.QuicClientOptions
import com.ditchoom.quic.QuicConnectionLife
import com.ditchoom.quic.QuicError
import com.ditchoom.quic.quiche.core.edge.StaleCopies
import com.ditchoom.quic.quiche.core.edge.VirtualPair
import com.ditchoom.quic.quiche.core.edge.public
import com.ditchoom.quic.tuning.FlowControl
import com.ditchoom.sansio.FieldName
import com.ditchoom.sansio.Fields
import com.ditchoom.sansio.testkit.orders.Effort
import com.ditchoom.sansio.testkit.orders.OrdersRun
import com.ditchoom.sansio.testkit.orders.World
import com.ditchoom.sansio.testkit.orders.everyOrder
import com.ditchoom.transport.tls.CertificateCheck
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlin.test.Test
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * HTTP/3 calls over real quiche on a virtual clock, in every order of what their app, the two ends and the path do. The pair cannot be stepped
 * from outside, so an order is chosen first, by a world that only writes it down, and then played on a pair of its own: what happens in it
 * is a third of a round trip apart, so that each thing meets the last one on its way.
 */
class Http3OrdersTest {
    private enum class Does(
        val words: String,
    ) {
        AsksUnread("a call begins whose app reads nothing"),
        AsksRead("a call begins whose app reads"),
        Reads("the app of the first call begins to read"),
        NothingHappens("half a second passes"),
        Leaves("the first caller leaves"),
        ServerCloses("the server closes the connection"),
        ClientCloses("the client closes the connection"),
        PathDies("the path goes dark"),
    }

    private class App(
        var reading: Boolean,
    ) : CallEvents {
        private val kept = ArrayDeque<ByteSegments>()
        val ends = ArrayList<Failure>()

        fun reads() {
            reading = true
            while (kept.isNotEmpty()) kept.removeFirst().close()
        }

        override fun started() = Unit

        override fun requestMoved() = Unit

        override fun requestLeft() = Unit

        override fun requestStopped(code: EndCode) = Unit

        override fun notProcessed(why: Failure) {
            ends += why
        }

        override fun head(response: ReceivedHead) = Unit

        override fun piece(content: ByteSegments) {
            kept.addLast(content)
            if (reading) reads()
        }

        override fun ended(
            end: End,
            trailers: Fields,
        ) {
            ends += end
        }
    }

    private val options =
        QuicClientOptions.Default
            .withApplicationProtocols(listOf(Http3Alpn))
            .withCertificateCheck(CertificateCheck.Skipped)
            .withIdleTimeout((IdleTimeout.After.of(5.seconds) as IdleTimeout.After.Made.Ok).timeout)
            .withPmtuDiscovery(PmtuDiscovery.Off)
            .withIncomingStreams(IncomingStreams.Accept())
            .withFlowControl(
                FlowControl.Default
                    .withInitialMaxData(1.MiB)
                    .withInitialMaxStreamDataBidiLocal(STREAM)
                    .withInitialMaxStreamDataBidiRemote(STREAM),
            )

    /** Whether the calls know that their connection is over once QUIC says so. */
    private val views = StaleCopies("the connection is over")

    private fun get(): RequestHead {
        val fields = FieldList(BufferFactory.deterministic())
        fields.add(FieldName("host"), "localhost")
        return RequestHead(Method.Get, RequestTarget("/"), HttpVersion.Http3, fields)
    }

    private suspend fun VirtualPair.runs(time: Duration) {
        val over = now() + time.inWholeNanoseconds
        runUntil(within = time, ready = VirtualPair.ReadyCoroutines.GoFirst) { now() >= over }
    }

    /** Plays [order]; what broke, or nothing. */
    private fun play(order: List<Does>): String {
        var fault = ""
        VirtualPair.with(options, oneWay = ONE_WAY) { pair ->
            val accepted = async { pair.accept() }
            pair.runUntil(ready = VirtualPair.ReadyCoroutines.GoFirst) { accepted.isCompleted }
            val server = accepted.await()
            val client = pair.client.connection.public()
            val serving =
                launch {
                    server.public().serveHttp3(InThePairsSteps) {
                        respond(h3Head(Status(200), Fields.Empty)) {
                            repeat(ANSWER / PIECE) {
                                val piece = BufferFactory.deterministic().allocate(PIECE.bytes)
                                repeat(PIECE) { piece.writeByte(1) }
                                piece.resetForRead()
                                try {
                                    if (write(piece).fold({ false }, { true })) return@repeat
                                } finally {
                                    piece.freeNativeMemory()
                                }
                            }
                        }
                    }
                }
            val ready = CompletableDeferred<Http3Connection>()
            val using =
                launch {
                    client.overHttp3 {
                        ready.complete(this)
                        awaitCancellation()
                    }
                }
            pair.runUntil(ready = VirtualPair.ReadyCoroutines.GoFirst) { ready.isCompleted }
            // As the connector's: the calls and the watches of the lane, ended with it.
            val calls = CoroutineScope(coroutineContext + SupervisorJob(coroutineContext.job))
            val lane = Http3Lane(ready.await(), calls, Scheme.Https, options.flowControl.initialMaxStreamDataBidiLocal).watching()
            val first = App(reading = false)
            val second = App(reading = true)
            val began = ArrayList<App>()
            var leave: () -> Unit = {}
            for (does in order) {
                when (does) {
                    Does.AsksUnread -> lane.begin(get(), MessageContent.None, first).let { leave = { it.leave() } }.also { began += first }
                    Does.AsksRead -> lane.begin(get(), MessageContent.None, second).let { }.also { began += second }
                    Does.Reads -> first.reads()
                    Does.NothingHappens -> pair.runs(500.milliseconds)
                    Does.Leaves -> leave()
                    Does.ServerCloses -> server.closeNow(QuicError.NoError)
                    Does.ClientCloses -> pair.client.connection.closeNow(QuicError.NoError)
                    Does.PathDies -> pair.defaultDark = true
                }
                repeat(STEP_MILLIS) {
                    pair.runs(1.milliseconds)
                    val quicOver = client.life() is QuicConnectionLife.Ended
                    val waiting = began.filter { it.ends.isEmpty() && !(it === first && Does.Leaves in order) }
                    views.look(order.joinToString { it.words }, "QUIC" to quicOver, "the calls" to (quicOver && waiting.isEmpty()))
                }
            }
            val left = Does.Leaves in order
            // Whether its app reads or not, a call hears the end of its connection: an idle one ends after five seconds.
            val connectionEnds = order.any { it == Does.ServerCloses || it == Does.ClientCloses || it == Does.PathDies }
            pair.runs(SETTLE)
            for (app in began) {
                val name = if (app === first) "the first call" else "the second call"
                if (app === first && left) continue
                if (app.ends.size > 1) fault = "$name ended ${app.ends.size} times: ${app.ends}"
                if (app.ends.isEmpty() && (connectionEnds || app.reading)) fault = "$name never heard its end"
                if (app.ends.any { it is End.ByUs } && Does.ClientCloses !in order) fault = "$name was told that we ended it: ${app.ends}"
            }
            first.reads()
            calls.cancel()
            using.cancel()
            serving.cancel()
            pair.runs(1.seconds)
        }
        return fault
    }

    private fun world(): World.() -> Unit =
        {
            val order = ArrayList<Does>()
            comes(Does.AsksUnread.words) { order += Does.AsksUnread }
            // In this order where nothing else is asked for: the most ordinary orders are run first.
            for (does in listOf(Does.NothingHappens, Does.AsksRead, Does.ServerCloses, Does.ClientCloses, Does.PathDies)) {
                may(does.words) {
                    order +=
                        does
                }
            }
            for (does in listOf(Does.Reads, Does.Leaves)) may(does.words, whenever = { Does.AsksUnread in order }) { order += does }
            inTheEnd("every call hears one end, and of the right side") { play(order).let { it.isEmpty() || throw AssertionError(it) } }
        }

    internal fun every(effort: Effort): OrdersRun = everyOrder(effort, world()).also { println(views) }

    @Test
    fun everyCallHearsOneEndWhateverComesFirst() = every(Effort.Default.withRuns(60).withSamples(20)).let { }

    private companion object {
        val STREAM: ByteCount = 64.KiB
        const val PIECE = 16 * 1024
        const val ANSWER = 256 * 1024
        val ONE_WAY = 5.milliseconds
        const val STEP_MILLIS = 3
        val SETTLE = 12.seconds
    }
}
