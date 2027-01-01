package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.buffer.bytes
import com.ditchoom.io.write
import com.ditchoom.outcome.getOrElse
import com.ditchoom.quic.QuicClientOptions
import com.ditchoom.quic.QuicCloseException
import com.ditchoom.quic.openStream
import com.ditchoom.quic.quiche.ScopedReadResult
import com.ditchoom.quic.quiche.read
import com.ditchoom.quic.tuning.FlowControl
import com.ditchoom.transport.tls.ApplicationProtocol
import com.ditchoom.transport.tls.CertificateCheck
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.launch
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * What `write { }` built is what the peer reads, byte for byte, also when the stream's queue is full and the run is copied. The peer reads
 * nothing until the window and the queue are full, so the order is forced. On virtual time.
 */
class ScopedWritePastAFullQueueVirtualTests {
    /** Each write is one run, as large as a run the queue keeps without a copy. */
    @Test
    fun writesOfOneLargeRun() = arrivesAsWritten(List(12) { 16_384 })

    /** One write of several runs, the last of which is large, finds the queue full. */
    @Test
    fun oneWriteOfManyRuns() = arrivesAsWritten(listOf(105_536))

    private fun arrivesAsWritten(sizes: List<Int>) =
        VirtualPair.with(OPTIONS) { pair ->
            val serverSide = pair.accept()
            val full = CompletableDeferred<Unit>()
            val total = sizes.sum()
            var got = 0
            var firstWrong = NONE
            val reading =
                launch {
                    val stream = serverSide.acceptStream()
                    full.await()
                    try {
                        while (
                            stream.read(1.hours) {
                                while (it.remaining() > 0) {
                                    if (it.readByte() != byteAt(got) && firstWrong == NONE) firstWrong = got
                                    got++
                                }
                            } is ScopedReadResult.Data<*>
                        ) {
                            Unit
                        }
                    } catch (ended: QuicCloseException) {
                        // The close may overtake the read of the FIN.
                    }
                }
            val block =
                launch {
                    pair.client.connection.public().asBlock { connection ->
                        connection
                            .openStream {
                                var at = 0
                                for (size in sizes) {
                                    write { repeat(size) { writeByte(byteAt(at++)) } }.getOrElse { error("not written: $it") }
                                }
                            }.getOrElse { error("no stream: $it") }
                    }
                }
            pair.runFor(300.milliseconds)
            full.complete(Unit)
            pair.runUntil(within = 30.seconds) { block.isCompleted }
            pair.runFor(300.milliseconds)
            reading.cancel()

            assertEquals(NONE, firstWrong, "the first byte that is not the one written there")
            assertEquals(total, got, "the bytes of the writes, and no others")
        }

    private companion object {
        const val NONE = -1
        const val WINDOW = 65_536
        val OPTIONS =
            QuicClientOptions.Default
                .withApplicationProtocols(listOf(ApplicationProtocol("test")))
                .withCertificateCheck(CertificateCheck.Skipped)
                .withFlowControl(
                    FlowControl.Default
                        .withInitialMaxStreamDataBidiLocal(WINDOW.bytes)
                        .withInitialMaxStreamDataBidiRemote(WINDOW.bytes),
                )

        /** Never zero, and no period a run or a chunk could share. */
        fun byteAt(index: Int): Byte = (1 + index % 251).toByte()
    }
}
