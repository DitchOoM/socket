package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.pool.BufferPool
import com.ditchoom.quic.IdleTimeout
import com.ditchoom.quic.IncomingStreams
import com.ditchoom.quic.PeerVerification
import com.ditchoom.quic.PmtuDiscovery
import com.ditchoom.quic.QuicAppErrorCode
import com.ditchoom.quic.QuicIncomingStream
import com.ditchoom.quic.QuicOptions
import com.ditchoom.quic.QuicReceiveStream
import com.ditchoom.quic.QuicSendStream
import com.ditchoom.quic.QuicStream
import com.ditchoom.quic.QuicStreamId
import com.ditchoom.quic.QuicStreamLimit
import com.ditchoom.quic.SendEnd
import com.ditchoom.quic.handleStreams
import com.ditchoom.quic.openSendStream
import com.ditchoom.quic.openStream
import com.ditchoom.quic.quiche.core.conn.CallerPlace
import com.ditchoom.quic.quiche.core.conn.ConnWork
import com.ditchoom.quic.quiche.core.conn.Inside
import com.ditchoom.quic.quiche.core.life.ConnEnd
import com.ditchoom.quic.quiche.read
import com.ditchoom.quic.read
import com.ditchoom.transport.ApplicationProtocol
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import kotlin.coroutines.coroutineContext
import kotlin.test.Test
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

/**
 * A stream's credit comes back, and its entry leaves the table, however the peer's bytes, FIN or reset and our stop,
 * abandon, return or sweep are ordered. The stream limit is two and every cell opens three streams one after another, so a
 * stream that keeps its credit leaves the third open waiting. Every step is a forced order on the virtual link.
 */
class CoreStreamCreditVirtualTests {
    private enum class Shape { PeerBidirectional, PeerUnidirectional, OursBidirectional }

    private enum class Arrival { None, Data, DataFin, Reset }

    private enum class Ending { Stop, Abandon, Returned, Sweep }

    private enum class Order { ArrivalFirst, EndingFirst }

    private val options =
        QuicOptions(
            applicationProtocols = listOf(ApplicationProtocol("test")),
            peerVerification = PeerVerification.Skipped,
            idleTimeout = IdleTimeout.After(30.seconds),
            pmtuDiscovery = PmtuDiscovery.Off,
            incomingStreams = IncomingStreams.Accept(QuicStreamLimit(LIMIT), QuicStreamLimit(LIMIT)),
        )

    @Test fun peerBidirectionalOnTheServer() = table(Shape.PeerBidirectional, usIsServer = true)

    @Test fun peerBidirectionalOnTheClient() = table(Shape.PeerBidirectional, usIsServer = false)

    @Test fun peerUnidirectionalOnTheServer() = table(Shape.PeerUnidirectional, usIsServer = true)

    @Test fun peerUnidirectionalOnTheClient() = table(Shape.PeerUnidirectional, usIsServer = false)

    @Test fun oursBidirectionalOnTheServer() = table(Shape.OursBidirectional, usIsServer = true)

    @Test fun oursBidirectionalOnTheClient() = table(Shape.OursBidirectional, usIsServer = false)

    private fun table(
        shape: Shape,
        usIsServer: Boolean,
    ) {
        val red = ArrayList<String>()
        for (arrival in Arrival.entries) {
            for (ending in Ending.entries) {
                for (order in Order.entries) {
                    for (sendEarly in if (shape == Shape.PeerUnidirectional) listOf(false) else listOf(false, true)) {
                        val failure = runCatching { cell(shape, usIsServer, arrival, ending, order, sendEarly) }.exceptionOrNull()
                        if (failure != null) red += "$arrival/$ending/$order/sendEarly=$sendEarly: ${failure.message}"
                    }
                }
            }
        }
        assertTrue(red.isEmpty(), "$shape usIsServer=$usIsServer: ${red.size} red cells\n" + red.joinToString("\n"))
    }

    /** Whether the stream is expected to leave: an abandoned stream the peer never finishes stays until it does. */
    private fun leaves(
        arrival: Arrival,
        ending: Ending,
    ) = ending != Ending.Abandon || arrival == Arrival.DataFin || arrival == Arrival.Reset

    private fun cell(
        shape: Shape,
        usIsServer: Boolean,
        arrival: Arrival,
        ending: Ending,
        order: Order,
        sendEarly: Boolean,
    ) = VirtualPair.with(options) { pair ->
        val server = pair.accept()
        val usCore = if (usIsServer) server else pair.client.connection
        val themCore = if (usIsServer) pair.client.connection else server
        val us = usCore.public()
        val them = themCore.public()
        val rounds = LIMIT.toInt() + 1
        val expectGone = leaves(arrival, ending)
        val incoming = Channel<Pair<QuicIncomingStream, CompletableDeferred<Unit>>>(Channel.UNLIMITED)
        val acceptor = if (shape == Shape.OursBidirectional) them else us
        try {
            launch {
                acceptor.handleStreams {
                    val gate = CompletableDeferred<Unit>()
                    incoming.trySend(this to gate)
                    gate.await()
                }
            }
            for (round in 0 until rounds) {
                // The opener waits for credit: past the limit, a stream that kept its credit leaves this open waiting.
                val gateOurs = CompletableDeferred<Unit>()
                val opener = if (shape == Shape.OursBidirectional) us else them
                var openedSend: QuicSendStream? = null
                var openedBoth: QuicStream? = null
                launch {
                    when (shape) {
                        Shape.PeerUnidirectional ->
                            opener.openSendStream {
                                openedSend = this
                                assertWritten(this, SendEnd.More)
                                gateOurs.await()
                            }
                        Shape.PeerBidirectional, Shape.OursBidirectional ->
                            opener.openStream {
                                openedBoth = this
                                openedSend = send
                                assertWritten(send, SendEnd.More)
                                gateOurs.await()
                            }
                    }
                }
                step("round $round: the open of stream ${round + 1} of $LIMIT (credit)") {
                    pair.runUntil(within = 3.seconds) {
                        openedSend !=
                            null
                    }
                }
                pair.runFor(pair.oneWay * 4)
                val (peerSide, gate) = incomingOf(pair, incoming)
                val sender = if (shape == Shape.OursBidirectional) (peerSide as QuicStream).send else openedSend!!
                val receive: QuicReceiveStream =
                    when (shape) {
                        Shape.OursBidirectional -> openedBoth!!.receive
                        else -> if (peerSide is QuicStream) peerSide.receive else peerSide as QuicReceiveStream
                    }
                // What reads the opener's bytes to the end on the side that is not under test.
                if (shape == Shape.OursBidirectional) launch { runCatching { drain((peerSide as QuicStream).receive) } }
                // Our sending direction, where the stream has one, ends as a handler's would: before the rest, or after it.
                val ourSend: QuicSendStream? =
                    when (shape) {
                        Shape.PeerBidirectional -> (peerSide as QuicStream).send
                        Shape.OursBidirectional -> openedBoth!!.send
                        Shape.PeerUnidirectional -> null
                    }
                if (sendEarly && ourSend != null) {
                    launch { ourSend.finish() }
                    pair.runFor(pair.oneWay * 4)
                }
                val arrive: suspend () -> Unit = {
                    when (arrival) {
                        Arrival.None -> Unit
                        Arrival.Data -> launch { assertWritten(sender, SendEnd.More) }
                        Arrival.DataFin -> launch { assertWritten(sender, SendEnd.Finish) }
                        Arrival.Reset -> sender.reset(QuicAppErrorCode(PEER_CODE))
                    }
                    pair.runFor(pair.oneWay * 4)
                }
                val end: suspend () -> Unit = {
                    when (ending) {
                        Ending.Stop -> receive.stop(QuicAppErrorCode(OUR_CODE))
                        Ending.Abandon -> usCore.abandon(receive.id)
                        Ending.Sweep -> receive.seam.stopAfterLooking(QuicAppErrorCode(OUR_CODE))
                        Ending.Returned -> Unit
                    }
                    pair.runFor(pair.oneWay * 4)
                }
                when (order) {
                    Order.ArrivalFirst -> {
                        arrive()
                        end()
                    }
                    Order.EndingFirst -> {
                        end()
                        arrive()
                    }
                }
                if (!sendEarly && ending != Ending.Returned && ourSend != null) launch { ourSend.finish() }
                if (shape == Shape.OursBidirectional && ending != Ending.Returned) gateOurs.complete(Unit)
                if (shape != Shape.OursBidirectional) {
                    gateOurs.complete(Unit)
                    gate.complete(Unit)
                } else {
                    gate.complete(Unit)
                    gateOurs.complete(Unit)
                }
                pair.runFor(pair.oneWay * 8)
                extra = ""
                val live = LiveProbe()
                usCore.submit(live, CallerPlace.HandToLoop)
                pair.runUntil(within = 2.seconds) { live.count != UNANSWERED }
                extra = " [after round $round: ${live.count} entries; quiche: ${live.quiche}]"
            }
            pair.runFor(pair.oneWay * 8)
            if (expectGone) {
                val probe = LiveProbe()
                usCore.submitProbe(probe)
                step("the table's count") { pair.runUntil(within = 2.seconds) { probe.count != UNANSWERED } }
                assertTrue(probe.count == 0, "${probe.count} streams still hold an entry after $rounds rounds")
            }
        } finally {
            // A red cell leaves handlers and writes waiting: end them so the pair can stop.
            coroutineContext[Job]!!.children.forEach { it.cancel() }
        }
    }

    private suspend fun CoroutineScope.incomingOf(
        pair: VirtualPair,
        incoming: Channel<Pair<QuicIncomingStream, CompletableDeferred<Unit>>>,
    ): Pair<QuicIncomingStream, CompletableDeferred<Unit>> {
        var taken: Pair<QuicIncomingStream, CompletableDeferred<Unit>>? = null
        step("the stream reaching the acceptor") {
            pair.runUntil(within = 3.seconds) {
                taken = incoming.tryReceive().getOrNull()
                taken != null
            }
        }
        return checkNotNull(taken)
    }

    private var extra = ""

    private suspend fun step(
        what: String,
        block: suspend () -> Unit,
    ) {
        try {
            block()
        } catch (e: IllegalStateException) {
            throw IllegalStateException("$what: ${e.message?.lineSequence()?.first()}$extra")
        }
    }

    private suspend fun drain(receive: QuicReceiveStream) {
        var done = false
        while (!done) receive.seam.read { it.remaining() }.fold({ _ -> }, { done = true })
    }

    private suspend fun assertWritten(
        send: QuicSendStream,
        end: SendEnd,
    ) {
        send.seam.write(payload(), end)
    }

    private fun payload() =
        BufferPool.io.allocate(PAYLOAD.bytes).apply {
            repeat(PAYLOAD) { writeByte(it.toByte()) }
            resetForRead()
        }

    private class LiveProbe : ConnWork() {
        var count = UNANSWERED
        var quiche = ""

        override fun run(inside: Inside) {
            count = inside.streams.liveStreams()
            quiche =
                (0L until 16L).joinToString(" ") { id ->
                    val step = inside.streams.io.recv(QuicStreamId(id), 0L, 0)
                    "$id=" +
                        step.fold(
                            more = { "more" },
                            last = { "last" },
                            nothingYet = { "held" },
                            gone = { "gone" },
                            reset = { "reset" },
                            error = { "error" },
                        )
                }
        }

        override fun gone(end: ConnEnd) {
            count = -1
        }
    }

    private fun CoreConnection.submitProbe(probe: LiveProbe) = submit(probe, CallerPlace.HandToLoop)

    private companion object {
        val LIMIT = 2u
        const val PAYLOAD = 12 * 1024
        const val PEER_CODE = 7L
        const val OUR_CODE = 9L
        const val UNANSWERED = -2
    }
}
