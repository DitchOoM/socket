@file:OptIn(InternalIoApi::class)

package com.ditchoom.http.h3

import com.ditchoom.buffer.freeIfNeeded
import com.ditchoom.http.Responded
import com.ditchoom.http.h3.server.Http3ServerExchange
import com.ditchoom.http.h3.server.serveHttp3
import com.ditchoom.io.InternalIoApi
import com.ditchoom.quic.IdleTimeout
import com.ditchoom.quic.IncomingStreams
import com.ditchoom.quic.PmtuDiscovery
import com.ditchoom.quic.QuicClientOptions
import com.ditchoom.quic.QuicConnectionEnd
import com.ditchoom.quic.QuicStreamLimit
import com.ditchoom.quic.quiche.core.edge.VirtualPair
import com.ditchoom.quic.quiche.core.edge.public
import com.ditchoom.transport.tls.CertificateCheck
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.launch
import kotlin.concurrent.atomics.AtomicInt
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/** A client that lets go of request after request, over whole connections: what the server keeps for it is bounded. */
class StreamsLetGoVirtualTest {
    private val options =
        QuicClientOptions.Default
            .withApplicationProtocols(listOf(Http3Alpn))
            .withCertificateCheck(CertificateCheck.Skipped)
            .withIdleTimeout((IdleTimeout.After.of(120.seconds) as IdleTimeout.After.Made.Ok).timeout)
            .withPmtuDiscovery(PmtuDiscovery.Off)
            .withIncomingStreams(IncomingStreams.Accept())

    private fun served(
        answer: suspend Http3ServerExchange.() -> Responded,
        use: suspend CoroutineScope.(VirtualPair, QuicLink, CompletableDeferred<QuicConnectionEnd>) -> Unit,
    ) = VirtualPair.with(options, oneWay = 5.milliseconds) { pair ->
        val accepted = async { pair.accept() }
        pair.runUntil(within = 60.seconds) { accepted.isCompleted }
        val server = accepted.await().public()
        val over = CompletableDeferred<QuicConnectionEnd>()
        val serving = launch { over.complete(server.serveHttp3(InThePairsSteps) { answer() }) }
        val link = QuicLink(pair.client.connection.public(), ManualClock().config())
        try {
            use(pair, link, over)
        } finally {
            link.releasePool()
            serving.cancel()
        }
    }

    /**
     * Requests, each [begun] and let go, [AT_ONCE] at a time, until there were [count], the connection is [over] or the server lets the client
     * open no more: how many there were.
     */
    private suspend fun CoroutineScope.letsGo(
        pair: VirtualPair,
        link: QuicLink,
        count: Int,
        over: CompletableDeferred<QuicConnectionEnd>,
        begun: suspend (H3Stream) -> Unit,
    ): Int {
        var gone = 0
        while (gone < count && !over.isCompleted) {
            val opening = async { List(minOf(AT_ONCE, count - gone)) { link.openStream(ReceiveAbandoned.Nobody).also { begun(it) } } }
            pair.runFor(20.milliseconds)
            if (!opening.isCompleted) {
                opening.cancel()
                return gone
            }
            val streams = opening.await()
            for (stream in streams) stream.reset(Http3ErrorCode.REQUEST_CANCELLED)
            pair.runFor(30.milliseconds)
            gone += streams.size
        }
        return gone
    }

    /** A request that was let go counts as open until its handler returned: a client cannot leave more handlers behind than it may have requests. */
    @Test
    fun aRequestThatWasLetGoHoldsItsPlaceUntilItsHandlerReturns() {
        val live = AtomicInt(0)
        served({
            live.addAndFetch(1)
            awaitCancellation()
        }) { pair, link, over ->
            val head =
                H3Wire.section(
                    listOf(":method" to "GET", ":scheme" to "https", ":authority" to "a", ":path" to "/").map {
                        QpackHeaderField(it.first, it.second)
                    },
                )
            letsGo(pair, link, 500, over) {
                head.position(0)
                Http3StreamWriter.writeFrame(it, Http3Frame.Headers(head))
            }
            head.freeIfNeeded()
            assertEquals(QuicStreamLimit.Default.streams.toInt(), live.load())
        }
    }

    private companion object {
        const val AT_ONCE = 50
    }
}
