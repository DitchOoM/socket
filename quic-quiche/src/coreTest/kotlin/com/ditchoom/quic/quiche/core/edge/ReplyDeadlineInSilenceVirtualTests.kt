package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.pool.BufferPool
import com.ditchoom.io.Deadline
import com.ditchoom.outcome.getOrElse
import com.ditchoom.quic.IdleTimeout
import com.ditchoom.quic.IncomingStreams
import com.ditchoom.quic.PmtuDiscovery
import com.ditchoom.quic.QuicClientOptions
import com.ditchoom.quic.QuicStream
import com.ditchoom.quic.ScopedRead
import com.ditchoom.quic.SendEnd
import com.ditchoom.quic.StreamWrite
import com.ditchoom.quic.acceptEachStream
import com.ditchoom.quic.getOrElse
import com.ditchoom.quic.readEach
import com.ditchoom.quic.trust.QuicCertificateCheck
import com.ditchoom.transport.tls.ApplicationProtocol
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.launch
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * A server's reply, several congestion windows long, written with a deadline while the link carries nothing for longer
 * than that deadline, on a real core pair over a 400 ms one-way path, on virtual time.
 *
 * This is the run seed 71 drew on `perf/quic-bulk-batching-wip` (the 4.x driver with command batching), made
 * deterministic. There the handler's write waited on quiche's send capacity while every retransmission of the reply's
 * first window was lost for 30 s; its deadline passed with 12620 of 34812 bytes handed over, the stream was left open,
 * and the client held them, with neither an end nor a reset, until its idle timeout. The core's write does not wait on
 * the link: the reply is taken whole, the handler returns, and the client reads all of it and its end once the link
 * carries again.
 */
class ReplyDeadlineInSilenceVirtualTests {
    private val options =
        QuicClientOptions.Default
            .withApplicationProtocols(listOf(ApplicationProtocol("test")))
            .withCertificateCheck(QuicCertificateCheck.Skipped)
            .withIdleTimeout((IdleTimeout.After.of(120.seconds) as IdleTimeout.After.Made.Ok).timeout)
            .withPmtuDiscovery(PmtuDiscovery.Off)
            .withIncomingStreams(IncomingStreams.Accept())

    @Test
    fun aReplyWrittenWhileTheLinkIsSilentPastItsDeadlineArrivesWholeWithItsEnd() =
        VirtualPair.with(options, oneWay = 400.milliseconds) { pair ->
            val server = pair.accept().public()
            val client = pair.client.connection.public()
            val read = CompletableDeferred<Unit>()
            val silent = CompletableDeferred<Unit>()
            val wrote = CompletableDeferred<StreamWrite>()
            val handling =
                launch {
                    server.acceptEachStream {
                        val stream = this as QuicStream
                        stream.receive.seam.readEach { }
                        read.complete(Unit)
                        silent.await()
                        wrote.complete(stream.send.seam.writeAndFree(bytes(REPLY), SendEnd.More, Deadline.Within(DEADLINE)))
                    }
                }
            try {
                lateinit var stream: QuicStream
                var requested = false
                launch {
                    stream = client.open().getOrElse { throw AssertionError("no stream: $it") }
                    assertIs<StreamWrite.Written>(stream.send.seam.writeAndFree(bytes(REQUEST), SendEnd.Finish))
                    requested = true
                }
                pair.runUntil { requested && read.isCompleted }
                var got = 0L
                var end: ScopedRead.NoData? = null
                launch { end = stream.receive.seam.readEach { got += it.remaining() } }
                // The link falls silent once the request is read, before the reply is written.
                pair.lose(End.Server, Int.MAX_VALUE)
                pair.lose(End.Client, Int.MAX_VALUE)
                silent.complete(Unit)
                pair.runFor(SILENCE)
                val taken = if (wrote.isCompleted) wrote.await() else null
                assertIs<StreamWrite.Written>(taken, "the reply is taken whole while the link is silent")
                assertEquals(0L, got, "nothing of the reply crossed the silent link")

                pair.lose(End.Server, 0)
                pair.lose(End.Client, 0)
                pair.runUntil(within = 100.seconds) { end != null }
                assertEquals(ScopedRead.End.PeerFinished, end, "the reply ends with its FIN, after $got bytes")
                assertEquals(REPLY.toLong(), got, "the client reads the whole reply")
            } finally {
                handling.cancel()
            }
        }

    private fun bytes(size: Int) =
        BufferPool.io.allocate(size.bytes).apply {
            repeat(size) { writeByte(it.toByte()) }
            resetForRead()
        }

    private companion object {
        const val REQUEST = 7

        /** The 4.x sim's reply: 34 812 bytes, several initial congestion windows. */
        const val REPLY = 34_812
        val DEADLINE = 3.seconds

        /** Longer than the 30 s the seed-71 run went without an answer, and ten times [DEADLINE]. */
        val SILENCE = 35.seconds
    }
}
