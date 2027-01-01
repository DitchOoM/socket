package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.buffer.bytes
import com.ditchoom.io.write
import com.ditchoom.quic.QuicClientOptions
import com.ditchoom.quic.QuicCloseException
import com.ditchoom.quic.openStream
import com.ditchoom.quic.quiche.ScopedReadResult
import com.ditchoom.quic.quiche.read
import com.ditchoom.quic.tuning.FlowControl
import com.ditchoom.transport.tls.ApplicationProtocol
import com.ditchoom.transport.tls.CertificateCheck
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.launch
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.nanoseconds
import kotlin.time.Duration.Companion.seconds

/**
 * A connection's block is cancelled while it writes a stream whose peer reads nothing. What a write took still goes to the peer before the
 * stream is reset, so how long the close takes follows one fact alone: whether all of it fits the peer's window. What fits is acknowledged
 * and the close is quick. One byte past it waits in the stream's queue for a reader, at most the close's ten seconds. On virtual time.
 */
class CancelledWriterOnAFullWindowVirtualTests {
    @Test
    fun whatFitsThePeersWindowIsAcknowledgedAndTheCloseIsQuick() {
        val close = cancelledAfterWriting(WINDOW, Reader.Never)
        assertTrue(close.took < 1.seconds, "took ${close.took}")
    }

    @Test
    fun oneBytePastTheWindowWaitsForAReaderUntilTheLimit() {
        val close = cancelledAfterWriting(WINDOW + 1, Reader.Never)
        assertTrue(close.took in 9.5.seconds..10.5.seconds, "took ${close.took}")
    }

    /** What the wait is for: a peer that reads late gets every byte a write took, and the close is over as soon as it has them. */
    @Test
    fun aPeerThatReadsDuringTheWaitGetsEveryByteAndEndsIt() {
        val close = cancelledAfterWriting(WINDOW + PAST, Reader.AfterTheCancel)
        assertTrue(close.took in READS_AFTER..READS_AFTER + 1.seconds, "took ${close.took}")
        assertEquals((WINDOW + PAST).toLong(), close.got, "every byte the writes took")
    }

    private enum class Reader { Never, AfterTheCancel }

    private class Close(
        val took: Duration,
        val got: Long,
    )

    private fun cancelledAfterWriting(
        count: Int,
        reader: Reader,
    ): Close {
        var took = Duration.ZERO
        var got = 0L
        VirtualPair.with(OPTIONS) { pair ->
            val serverSide = pair.accept()
            val reads = CompletableDeferred<Unit>()
            val reading =
                launch {
                    val stream = serverSide.acceptStream()
                    reads.await()
                    try {
                        while (stream.read(1.hours) { got += it.remaining() } is ScopedReadResult.Data<*>) Unit
                    } catch (ended: QuicCloseException) {
                        // The close may overtake the read of the reset.
                    }
                }
            val written = CompletableDeferred<Unit>()
            val block =
                launch {
                    pair.client.connection.public().asBlock { connection ->
                        connection.openStream {
                            write { repeat(count) { writeByte(1) } }.let { }
                            written.complete(Unit)
                            awaitCancellation()
                        }
                    }
                }
            pair.runUntil { written.isCompleted }
            pair.runFor(300.milliseconds)
            val start = pair.now()
            block.cancel()
            when (reader) {
                Reader.Never -> Unit
                Reader.AfterTheCancel -> {
                    pair.runFor(READS_AFTER)
                    reads.complete(Unit)
                }
            }
            pair.runUntil(within = 30.seconds) { pair.client.connection.end() is EdgeEnd.Ended }
            took = (pair.now() - start).nanoseconds
            pair.runUntil { block.isCompleted }
            reading.cancel()
        }
        return Close(took, got)
    }

    private companion object {
        const val WINDOW = 65_536
        const val PAST = 40_000
        val READS_AFTER = 3.seconds
        val OPTIONS =
            QuicClientOptions.Default
                .withApplicationProtocols(listOf(ApplicationProtocol("test")))
                .withCertificateCheck(CertificateCheck.Skipped)
                .withFlowControl(
                    FlowControl.Default
                        .withInitialMaxStreamDataBidiLocal(WINDOW.bytes)
                        .withInitialMaxStreamDataBidiRemote(WINDOW.bytes),
                )
    }
}
