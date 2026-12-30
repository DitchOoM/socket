@file:OptIn(InternalIoApi::class)

package com.ditchoom.http.h3

import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.pool.BufferPool
import com.ditchoom.io.InternalIoApi
import com.ditchoom.quic.IdleTimeout
import com.ditchoom.quic.IncomingStreams
import com.ditchoom.quic.PmtuDiscovery
import com.ditchoom.quic.QuicClientOptions
import com.ditchoom.quic.SendEnd
import com.ditchoom.quic.quiche.core.edge.VirtualPair
import com.ditchoom.quic.quiche.core.edge.public
import com.ditchoom.quic.trust.QuicCertificateCheck
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * A request's head goes to the stream's send queue, and to quiche when the connection's loop next runs. A request reset in between
 * reaches nobody: quiche never made its stream and sends no RESET_STREAM, so the peer has nothing to acknowledge or to cancel
 * (RFC 9204 section 2.1.1), and only this side can let go of what the head references. The order is forced: the loop runs only when
 * the pair does.
 */
class QpackResetBeforeTheFeedVirtualTest {
    private val options =
        QuicClientOptions.Default
            .withApplicationProtocols(listOf(Http3Alpn))
            .withCertificateCheck(QuicCertificateCheck.Skipped)
            .withIdleTimeout((IdleTimeout.After.of(120.seconds) as IdleTimeout.After.Made.Ok).timeout)
            .withPmtuDiscovery(PmtuDiscovery.Off)
            .withIncomingStreams(IncomingStreams.Accept())

    private class Request(
        val stream: H3Stream,
        val driver: QpackEncoderDriver,
        val pool: BufferPool,
    ) {
        suspend fun head(): SectionToSend =
            driver.encodeSection(listOf(QpackHeaderField("x-a", "1")), stream.streamId.toHttp3StreamId(), pool)

        fun cancel() = stream.endRequest(Http3ErrorCode.REQUEST_CANCELLED, ResetWhy.Cancelled)
    }

    /** [order] on a client's request stream over quiche, then the pair runs: how many streams the encoder still remembers. */
    private fun outstandingAfter(
        expected: Int,
        order: suspend VirtualPair.(Request) -> Unit,
    ) = VirtualPair.with(options, oneWay = 5.milliseconds) { pair ->
        val accepted = async { pair.accept() }
        pair.runUntil(within = 60.seconds) { accepted.isCompleted }
        val link = QuicLink(pair.client.connection.public(), ManualClock().config())
        try {
            val opening = async { link.openStream(ReceiveAbandoned.Nobody) }
            pair.runUntil(within = 10.seconds) { opening.isCompleted }
            val driver = QpackEncoderDriver(4096.bytes, 100) { }
            driver.setCapacity(4096.bytes)
            pair.order(Request(opening.await(), driver, link.pool))
            pair.runFor(100.milliseconds)
            assertEquals(expected, driver.outstandingStreams())
        } finally {
            link.releasePool()
        }
    }

    @Test
    fun aHeadResetBeforeQuicheHadItIsLetGo() =
        outstandingAfter(expected = 0) { request ->
            request.head().sendOn(request.stream, SendEnd.More)
            request.cancel()
        }

    @Test
    fun aHeadWithItsFinResetBeforeQuicheHadItIsLetGo() =
        outstandingAfter(expected = 0) { request ->
            // The send waits until quiche took the FIN, and is cancelled as it waits.
            coroutineScope {
                val sending = launch(start = CoroutineStart.UNDISPATCHED) { request.head().sendOn(request.stream, SendEnd.Finish) }
                sending.cancelAndJoin()
            }
            request.cancel()
        }

    /** The other order: the head went out, so the peer hears of the reset and cancels, whatever it read. */
    @Test
    fun aHeadResetOnceQuicheHadItIsThePeersToLetGo() =
        outstandingAfter(expected = 1) { request ->
            request.head().sendOn(request.stream, SendEnd.More)
            runFor(1.milliseconds)
            request.cancel()
        }
}
