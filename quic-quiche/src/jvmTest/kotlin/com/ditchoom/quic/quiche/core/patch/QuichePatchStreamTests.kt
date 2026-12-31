package com.ditchoom.quic.quiche.core.patch

import com.ditchoom.buffer.bytes
import com.ditchoom.quic.QuicStreamId
import com.ditchoom.quic.forServer
import com.ditchoom.quic.quiche.DEFAULT_PATH_LATENCY
import com.ditchoom.quic.quiche.NO_STREAM_COUNT
import com.ditchoom.quic.quiche.QuichePairByHand
import com.ditchoom.quic.quiche.STREAM_COUNT_ACKED
import com.ditchoom.quic.quiche.STREAM_COUNT_OWED
import com.ditchoom.quic.quiche.STREAM_COUNT_SENT
import com.ditchoom.quic.quiche.STREAM_COUNT_WRITTEN
import com.ditchoom.quic.quiche.StreamRecvResult
import com.ditchoom.quic.quiche.core.stream.QUICHE_ERR_STREAM_STOPPED
import com.ditchoom.quic.quiche.jvmMigrationSimEnv
import com.ditchoom.quic.quiche.migrationSimOptions
import com.ditchoom.quic.tuning.FlowControl
import com.ditchoom.testkit.flight.recordedTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * Regression guards for the quiche patches that fix stream FIN handling and the receive-gap counter. Each test stages one
 * wire order on a real quiche pair; it goes red when the patch it names is reverted alone.
 */
class QuichePatchStreamTests {
    private val env = jvmMigrationSimEnv()

    /**
     * quiche counts the ack-eliciting packets that arrive after a gap of at least two packet numbers
     * (`quiche_conn_recv_gaps`, patched in by `0029-recv-gap-counter.patch`): RFC 9000 §13.2.1's trigger for an
     * immediate ACK, and the only loss a pure receiver can see. A flight delivered whole counts none; the
     * same flight with one datagram lost counts none either (quiche itself skips single packet numbers, so a
     * gap of one is not evidence); with its first two datagrams lost it counts one, the datagram after the
     * gap; the lost ones arriving late fill the hole and count nothing more.
     *
     * Red against a quiche built without the `socket_recv_gaps += 1` line of the patch.
     */
    @Test
    fun aPacketThatArrivesAfterAGapIsCountedAndAnInOrderOneIsNot() =
        recordedTest {
            val pair = QuichePairByHand.open(env)
            try {
                val stream = QuicStreamId(0)
                pair.settle()
                assertEquals(7, pair.streamSend(pair.client, stream, "request", fin = true))
                pair.settle()
                val reply = "reply;".repeat(STAGED_REPLY_BYTES / 6)

                val before = pair.recvGaps(pair.client)
                assertEquals(reply.length, pair.streamSend(pair.server, stream, reply, fin = false))
                val whole = pair.sends(pair.server)
                assertTrue(whole.size >= 4, "the reply must span at least four datagrams, was ${whole.size}")
                pair.deliver(whole, pair.client)
                assertEquals(before, pair.recvGaps(pair.client), "a flight delivered in order has no gap")
                pair.settle()

                assertEquals(reply.length, pair.streamSend(pair.server, stream, reply, fin = false))
                val flight = pair.sends(pair.server)
                assertTrue(flight.size >= 4, "the reply must span at least four datagrams, was ${flight.size}")
                pair.deliver(flight.drop(1), pair.client)
                assertEquals(before, pair.recvGaps(pair.client), "one packet number missing is not a gap quiche counts")
                pair.deliver(flight.take(1), pair.client)
                pair.settle()

                assertEquals(reply.length, pair.streamSend(pair.server, stream, reply, fin = false))
                val third = pair.sends(pair.server)
                assertTrue(third.size >= 4, "the reply must span at least four datagrams, was ${third.size}")
                pair.deliver(third.drop(2), pair.client)
                assertEquals(
                    before + 1,
                    pair.recvGaps(pair.client),
                    "the datagram after two lost ones is one gap, however many follow it",
                )
                pair.deliver(third.take(2), pair.client)
                assertEquals(before + 1, pair.recvGaps(pair.client), "the late datagrams fill the hole and are not counted again")
            } finally {
                pair.close()
            }
        }

    /**
     * A stream's send counts survive its RESET_STREAM (`quiche_conn_stream_send_count`, patched in by
     * `0032-stream-send-counts-ffi.patch`). Upstream's `SendBuf::reset` marks everything up to the reset offset acknowledged, so
     * after a reset "acked" is the whole write and what the peer really had is lost. Here the peer acknowledges a prefix of
     * a reply, the sender resets the stream, and the counts still say how much was written, how much was sent and that only
     * a prefix was acknowledged.
     *
     * Red against a quiche built without the `socket_reset_counts` save in `SendBuf::reset`.
     */
    @Test
    fun aResetKeepsTheCountsOfWhatWasWrittenSentAndAcknowledged() =
        recordedTest {
            val pair = QuichePairByHand.open(env)
            try {
                val stream = QuicStreamId(0)
                pair.settle()
                assertEquals(7, pair.streamSend(pair.client, stream, "request", fin = true))
                pair.settle()
                assertEquals(7 to true, pair.readAll(pair.server, stream))
                val reply = "reply;".repeat(STAGED_REPLY_BYTES / 6)
                assertEquals(reply.length, pair.streamSend(pair.server, stream, reply, fin = false))
                val flight = pair.sends(pair.server)
                assertTrue(flight.size >= 4, "the reply must span at least four datagrams, was ${flight.size}")
                // The client sees the first two datagrams and acknowledges them; the rest never arrive.
                pair.deliver(flight.take(2), pair.client)
                pair.deliver(pair.sends(pair.client), pair.server)

                val written = pair.streamSendCount(pair.server, stream, STREAM_COUNT_WRITTEN)
                val sent = pair.streamSendCount(pair.server, stream, STREAM_COUNT_SENT)
                val acked = pair.streamSendCount(pair.server, stream, STREAM_COUNT_ACKED)
                assertEquals(reply.length.toLong(), written, "everything the application wrote")
                assertTrue(sent in 1..written, "sent $sent of $written")
                assertTrue(acked in 1 until sent, "the peer acknowledged a prefix, $acked of $sent sent")

                assertEquals(0, pair.streamShutdown(pair.server, stream, direction = 1, error = 7))
                assertEquals(written, pair.streamSendCount(pair.server, stream, STREAM_COUNT_WRITTEN), "written after the reset")
                assertEquals(sent, pair.streamSendCount(pair.server, stream, STREAM_COUNT_SENT), "sent after the reset")
                assertEquals(acked, pair.streamSendCount(pair.server, stream, STREAM_COUNT_ACKED), "acknowledged after the reset")
                assertEquals(
                    NO_STREAM_COUNT,
                    pair.streamSendCount(pair.server, QuicStreamId(8), STREAM_COUNT_ACKED),
                    "a stream quiche never held has no counts",
                )
            } finally {
                pair.close()
            }
        }

    /**
     * A FIN written after a stream's last bytes were sent, while an earlier range of it waits to be
     * retransmitted, is still sent.
     *
     * quiche drops a stream from its send queue once nothing it holds is flushable, and counted only data:
     * the stream was already queued for the retransmission, so the FIN did not queue it again, the
     * retransmission went out without the FIN (it ends mid-stream), and the stream left the queue with the
     * FIN never sent. The peer read the whole reply and never its end; a server closing once its writes are
     * acknowledged waited for a FIN it would never send. The sim's reply-after-close scenario reached this
     * order at random (seed 12, about one run in ten); here it is staged.
     */
    @Test
    fun aFinWrittenWhileAnEarlierRangeAwaitsRetransmissionIsStillSent() =
        recordedTest {
            val pair = QuichePairByHand.open(env)
            try {
                val stream = QuicStreamId(0)
                pair.settle()
                assertEquals(7, pair.streamSend(pair.client, stream, "request", fin = true))
                pair.settle()
                assertEquals(7 to true, pair.readAll(pair.server, stream))

                // The reply goes out in several datagrams, its last bytes included, without the FIN.
                val reply = "reply;".repeat(STAGED_REPLY_BYTES / 6)
                assertEquals(reply.length, pair.streamSend(pair.server, stream, reply, fin = false))
                val flight = pair.sends(pair.server)
                assertTrue(flight.size >= 4, "the reply must span at least four datagrams to stage a loss, was ${flight.size}")
                // The first is lost; the client acknowledges the rest, which declares it lost: its
                // range now waits to be retransmitted.
                pair.deliver(flight.drop(1), pair.client)
                pair.deliver(pair.sends(pair.client), pair.server)
                // The handler closes the stream now.
                assertEquals(0, pair.streamSend(pair.server, stream, "", fin = true))
                pair.settle()

                assertEquals(
                    reply.length to true,
                    pair.readAll(pair.client, stream),
                    "the client must read the whole reply and its end",
                )
            } finally {
                pair.close()
            }
        }

    /**
     * A FIN that arrives on a retransmission of bytes the reader has already consumed still ends the stream.
     *
     * The client writes its request and then its FIN in two packets. The server reads the request, but its ACK is
     * lost, and so is the FIN-only packet; the client then retransmits both as one STREAM frame: offset 0, the whole
     * request, FIN set. Every byte of that frame is a duplicate and the FIN is the only new fact in it. A receiver
     * that records the final size and then discards the frame as a duplicate holds a stream that has ended but that
     * nobody can see end, and each later FIN-only copy is discarded because the final size is already known.
     *
     * Holds since quiche 0.30.2 (upstream a237d405, "deliver the first FIN carried by consumed data"), which replaced our patch 0033; the test stays.
     */
    @Test
    fun aFinRetransmittedWithBytesTheReaderAlreadyConsumedEndsTheStream() =
        recordedTest {
            val pair = QuichePairByHand.open(env)
            try {
                val stream = QuicStreamId(0)
                pair.settle()
                assertEquals(REQUEST_TEXT.length, pair.streamSend(pair.client, stream, REQUEST_TEXT, fin = false))
                val request = pair.sends(pair.client)
                pair.elapse(DEFAULT_PATH_LATENCY)
                pair.deliver(request, pair.server)
                assertEquals(
                    REQUEST_TEXT to false,
                    pair.readText(pair.server, stream),
                    "the server reads the request before the FIN exists",
                )

                // The server's acknowledgement of the request is lost, and so is the FIN-only packet.
                pair.elapse(DEFAULT_PATH_LATENCY)
                pair.sends(pair.server)
                assertEquals(0, pair.streamSend(pair.client, stream, "", fin = true))
                assertTrue(pair.sends(pair.client).isNotEmpty(), "the FIN leaves the client, to be lost")

                // The client's probes carry request and FIN in one frame; nothing the server sends reaches the client.
                var ending = false
                var waited = Duration.ZERO
                while (!ending && waited < FIN_DELIVERED_WITHIN) {
                    pair.elapse(RETRY_STEP)
                    waited += RETRY_STEP
                    pair.deliver(pair.sends(pair.client), pair.server)
                    pair.sends(pair.server)
                    ending = pair.readText(pair.server, stream).second
                }
                assertTrue(ending, "the client's FIN must end the server's read within $FIN_DELIVERED_WITHIN")
            } finally {
                pair.close()
            }
        }

    /**
     * A whole request that comes again after the server read it to its end is nothing new: the stream has no second end.
     *
     * The client writes its request with its FIN in one packet and the server reads both, but its ACK is lost, so the client
     * sends the frame again. Every byte and the FIN are duplicates.
     *
     * Holds in quiche 0.30.2 (upstream a237d405); it was red against a quiche that kept the FIN of every duplicate frame.
     */
    @Test
    fun aRequestThatComesAgainAfterItsEndWasReadHasNoSecondEnd() =
        recordedTest {
            val pair = QuichePairByHand.open(env)
            try {
                val stream = QuicStreamId(0)
                pair.settle()
                pair.streamSend(pair.client, stream, REQUEST_TEXT, fin = true)
                pair.elapse(DEFAULT_PATH_LATENCY)
                pair.deliver(pair.sends(pair.client), pair.server)
                assertEquals(REQUEST_TEXT to true, pair.readText(pair.server, stream), "the server reads the request to its end")

                pair.elapse(DEFAULT_PATH_LATENCY)
                pair.sends(pair.server)
                var again = 0
                var waited = Duration.ZERO
                while (waited < FIN_DELIVERED_WITHIN) {
                    pair.elapse(RETRY_STEP)
                    waited += RETRY_STEP
                    val probes = pair.sends(pair.client)
                    again += probes.size
                    pair.deliver(probes, pair.server)
                    pair.sends(pair.server)
                    val second = pair.readOnce(pair.server, stream, 1)
                    assertTrue(second !is StreamRecvResult.Data, "$waited after the end was read, the stream gave $second")
                }
                assertTrue(again > 0, "the client sends its request again")
            } finally {
                pair.close()
            }
        }

    /**
     * A FIN sent in a packet of its own, behind data that is then acknowledged, and then lost, is sent again.
     *
     * The shape of a handler that writes its reply and closes the stream. quiche counted a send side complete once its
     * data was acknowledged, and a zero-length FIN frame adds nothing to what is acknowledged, so the stream was
     * collected with its FIN unacknowledged: the peer read the whole reply and never its end.
     *
     * Holds since quiche 0.30.2 (upstream af8788e0, "track FIN acknowledgements separately", and 1128f945), which replaced our patch 0031; the test stays.
     */
    @Test
    fun aFinLostBehindAcknowledgedDataIsSentAgain() =
        recordedTest {
            val pair = QuichePairByHand.open(env)
            try {
                val stream = QuicStreamId(0)
                pair.settle()
                assertEquals(REQUEST_TEXT.length, pair.streamSend(pair.client, stream, REQUEST_TEXT, fin = true))
                pair.settle()
                assertEquals(REQUEST_TEXT.length to true, pair.readAll(pair.server, stream))

                // The reply's data leaves, then its FIN leaves in a packet of its own, which is lost.
                val reply = "reply;"
                assertEquals(reply.length, pair.streamSend(pair.server, stream, reply, fin = false))
                val data = pair.sends(pair.server)
                assertEquals(0, pair.streamSend(pair.server, stream, "", fin = true))
                assertTrue(pair.sends(pair.server).isNotEmpty(), "the FIN leaves the server, to be lost")

                // The data arrives and is acknowledged: the server's send side now has every data byte acknowledged.
                pair.elapse(DEFAULT_PATH_LATENCY)
                pair.deliver(data, pair.client)
                pair.elapse(DEFAULT_PATH_LATENCY)
                pair.deliver(pair.sends(pair.client), pair.server)
                assertEquals(reply to false, pair.readText(pair.client, stream), "the client reads the data, not yet its end")

                var ending = false
                var waited = Duration.ZERO
                while (!ending && waited < FIN_DELIVERED_WITHIN) {
                    pair.elapse(RETRY_STEP)
                    waited += RETRY_STEP
                    pair.deliver(pair.sends(pair.server), pair.client)
                    pair.deliver(pair.sends(pair.client), pair.server)
                    ending = pair.readText(pair.client, stream).second
                }
                assertTrue(ending, "the server's FIN must reach the client within $FIN_DELIVERED_WITHIN of being lost")
            } finally {
                pair.close()
            }
        }

    /**
     * A stream the peer stopped is kept until the peer acknowledged our RESET_STREAM (RFC 9000 section 3.1: the "Reset Recvd" state), also
     * when the application was told of the stop: a reset that is lost is then sent again for a stream that is there. The core learns
     * of a stop as this test does, by asking the stream's capacity.
     *
     * Holds since quiche 0.30.2 (upstream e4966ce5, "retain reset streams until RESET_STREAM is acknowledged"), which replaced our patch 0115; the test stays.
     */
    @Test
    fun aStreamThePeerStoppedIsKeptUntilOurResetIsAcknowledged() =
        recordedTest {
            val pair = QuichePairByHand.open(env)
            try {
                val stream = QuicStreamId(0)
                pair.settle()
                assertEquals(REQUEST_TEXT.length, pair.streamSend(pair.client, stream, REQUEST_TEXT, fin = true))
                pair.settle()
                assertEquals(REQUEST_TEXT.length to true, pair.readAll(pair.server, stream))

                assertEquals(0, pair.streamShutdown(pair.client, stream, direction = 0, error = 7))
                pair.deliver(pair.sends(pair.client), pair.server)
                assertEquals(QUICHE_ERR_STREAM_STOPPED.toLong(), pair.capacity(pair.server, stream), "the application is told")
                assertTrue(pair.sends(pair.server).isNotEmpty(), "the RESET_STREAM leaves the server, to be lost")
                assertEquals(0L, pair.streamSendCount(pair.server, stream, STREAM_COUNT_SENT), "the stream waits for the acknowledgement")

                var waited = Duration.ZERO
                while (pair.streamSendCount(pair.server, stream, STREAM_COUNT_SENT) != NO_STREAM_COUNT) {
                    assertTrue(waited < FIN_DELIVERED_WITHIN, "the reset, sent again, is acknowledged within $FIN_DELIVERED_WITHIN")
                    pair.elapse(RETRY_STEP)
                    waited += RETRY_STEP
                    pair.settle()
                }
                assertTrue(waited > Duration.ZERO, "it was sent again")
            } finally {
                pair.close()
            }
        }

    /**
     * A reset that comes after the FIN, while the data before it is missing, is told to the reader. quiche threw the data away and
     * gave the reader nothing in its place: it waited until the connection ended.
     *
     * Holds since quiche 0.30.2 (upstream 2f21a5ba, "preserve unread reset notifications after FIN"), which replaced our patch 0116; the test stays.
     */
    @Test
    fun aResetAfterAnEndThatWasNotReadIsToldToTheReader() =
        recordedTest {
            val pair = QuichePairByHand.open(env)
            try {
                val stream = QuicStreamId(0)
                pair.settle()
                val request = "request".repeat(STAGED_REPLY_BYTES / 7)
                assertEquals(request.length, pair.streamSend(pair.client, stream, request, fin = true))
                val flight = pair.sends(pair.client)
                assertTrue(flight.size >= 2, "the request must span two datagrams to lose the first, was ${flight.size}")
                // The end arrives, the beginning does not.
                pair.deliver(flight.drop(1), pair.server)
                assertEquals(StreamRecvResult.Done, pair.readOnce(pair.server, stream, 1), "the reader waits")

                assertEquals(0, pair.streamShutdown(pair.client, stream, direction = 1, error = 9))
                pair.deliver(pair.sends(pair.client), pair.server)
                assertIs<StreamRecvResult.Reset>(pair.readOnce(pair.server, stream, 1), "the reader is told of the reset")
            } finally {
                pair.close()
            }
        }

    /**
     * A stop reaches a server that writes nothing at the moment: quiche hands the stream out as writable, which is how the core learns of
     * it, also when the stream had room before and was handed out for that already.
     *
     * Red against a quiche built without `0122-stop-of-an-idle-stream-is-listed.patch`.
     */
    @Test
    fun aStopOfAStreamNobodyWritesIsListedForTheApplication() =
        recordedTest {
            val pair = QuichePairByHand.open(env)
            try {
                val stream = QuicStreamId(0)
                pair.settle()
                assertEquals(REQUEST_TEXT.length, pair.streamSend(pair.client, stream, REQUEST_TEXT, fin = false))
                pair.settle()
                assertEquals(stream.id, env.api.connStreamWritableNext(pair.server))
                assertTrue(env.api.connStreamWritableNext(pair.server) < 0, "its mark is taken")

                assertEquals(0, pair.streamShutdown(pair.client, stream, direction = 0, error = 7))
                pair.deliver(pair.sends(pair.client), pair.server)
                assertEquals(stream.id, env.api.connStreamWritableNext(pair.server), "the stop is told")
                assertEquals(QUICHE_ERR_STREAM_STOPPED.toLong(), pair.capacity(pair.server, stream))
                assertTrue(env.api.connStreamWritableNext(pair.server) < 0, "once")
            } finally {
                pair.close()
            }
        }

    /**
     * The same stop while the client gives the whole connection no more credit: quiche hands out no stream to write to then, and hands
     * out the stopped one all the same.
     *
     * Red against a quiche built without `0122-stop-of-an-idle-stream-is-listed.patch`.
     */
    @Test
    fun aStopIsToldWhileTheConnectionsCreditIsUsedUp() =
        recordedTest {
            val options = migrationSimOptions()
            val tight = options.withFlowControl(FlowControl.Default.withInitialMaxData(REQUEST_TEXT.length.bytes))
            val pair = QuichePairByHand.open(env, options = tight, serverOptions = options.forServer())
            try {
                val stream = QuicStreamId(0)
                val other = QuicStreamId(4)
                pair.settle()
                for (id in listOf(stream, other)) assertEquals(1, pair.streamSend(pair.client, id, "?", fin = false))
                pair.settle()
                // The credit goes on the other stream, but for a byte: the stop gives back too little for the client to announce more.
                assertEquals(1, pair.streamSend(pair.server, stream, "!", fin = false))
                val rest = REQUEST_TEXT.drop(1)
                assertEquals(rest.length, pair.streamSend(pair.server, other, rest, fin = false))
                pair.settle()
                assertEquals(0L, pair.capacity(pair.server, stream))
                assertTrue(env.api.connStreamWritableNext(pair.server) < 0, "nothing can be written")

                assertEquals(0, pair.streamShutdown(pair.client, stream, direction = 0, error = 7))
                pair.deliver(pair.sends(pair.client).take(1), pair.server)
                assertEquals(stream.id, env.api.connStreamWritableNext(pair.server), "the stop is told")
                assertEquals(QUICHE_ERR_STREAM_STOPPED.toLong(), pair.capacity(pair.server, stream))
                assertTrue(env.api.connStreamWritableNext(pair.server) < 0, "once")
            } finally {
                pair.close()
            }
        }

    private companion object {
        const val REQUEST_TEXT = "request"
        val RETRY_STEP = 100.milliseconds
        val FIN_DELIVERED_WITHIN = 30.seconds
    }

    /**
     * Whether the peer still owes an acknowledgement of a stream, its FIN included (`which` 3 of `quiche_conn_stream_send_count`,
     * patched in by `0133-stream-owes-ack-count.patch`): the bytes alone say nothing of a FIN that went after them. A stream that was reset owes nothing.
     */
    @Test
    fun aStreamOwesItsAcknowledgementUntilItsFinIsAcknowledgedToo() =
        recordedTest {
            val pair = QuichePairByHand.open(env)
            try {
                val stream = QuicStreamId(0)
                pair.settle()
                assertEquals(7, pair.streamSend(pair.client, stream, "request", fin = false))
                assertEquals(1L, pair.streamSendCount(pair.client, stream, STREAM_COUNT_OWED), "nothing was acknowledged")
                pair.settle()
                assertEquals(0L, pair.streamSendCount(pair.client, stream, STREAM_COUNT_OWED), "the bytes were, and no FIN went")
                assertEquals(0, pair.streamSend(pair.client, stream, "", fin = true))
                val fin = pair.sends(pair.client)
                assertEquals(7L, pair.streamSendCount(pair.client, stream, STREAM_COUNT_ACKED), "every byte is acknowledged")
                assertEquals(1L, pair.streamSendCount(pair.client, stream, STREAM_COUNT_OWED), "the FIN is not")
                pair.deliver(fin, pair.server)
                pair.settle()
                assertEquals(0L, pair.streamSendCount(pair.client, stream, STREAM_COUNT_OWED), "it is now")

                val other = QuicStreamId(4)
                assertEquals(7, pair.streamSend(pair.client, other, "request", fin = false))
                assertEquals(0, pair.streamShutdown(pair.client, other, direction = 1, error = 7))
                assertEquals(0L, pair.streamSendCount(pair.client, other, STREAM_COUNT_OWED), "a stream that was reset owes nothing")
            } finally {
                pair.close()
            }
        }
}

private const val STAGED_REPLY_BYTES = 6000
