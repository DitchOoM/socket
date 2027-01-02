package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.deterministic
import com.ditchoom.outcome.getOrElse
import com.ditchoom.quic.QuicAppErrorCode
import com.ditchoom.quic.QuicClientOptions
import com.ditchoom.quic.QuicConnection
import com.ditchoom.quic.QuicSendStream
import com.ditchoom.quic.QuicStreamUnfinished
import com.ditchoom.quic.QuicUnfinished
import com.ditchoom.quic.SendEnd
import com.ditchoom.quic.getOrElse
import com.ditchoom.quic.tuning.FlowControl
import com.ditchoom.quic.write
import com.ditchoom.transport.Shutdown
import com.ditchoom.transport.ShutdownReport
import com.ditchoom.transport.tls.ApplicationProtocol
import com.ditchoom.transport.tls.CertificateCheck
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * What a close reports of a stream that is over for its sender and not for its peer: finished, reset, or stopped by the peer. On a
 * real core client and server on virtual time.
 */
class CloseReportVirtualTests {
    @Test
    fun aFinishedStreamAnImmediateCloseOvertakesIsReported() =
        onAStream { rig ->
            rig.write(FITS, SendEnd.Finish)
            val stream = rig.owed(Shutdown.Immediate)
            assertEquals(FITS.bytes, stream.notSent + stream.sentNoAck, "no byte was acknowledged")
        }

    @Test
    fun aFinishedStreamWhoseLimitPassesIsReported() =
        onAStream { rig ->
            rig.pair.hold(End.Server)
            rig.write(FITS, SendEnd.Finish)
            val stream = rig.owed(Shutdown.Graceful(1.seconds))
            assertEquals(FITS.bytes, stream.notSent + stream.sentNoAck)
        }

    @Test
    fun whatThePeersStopDroppedFromTheQueueIsReported() =
        onAStream { rig ->
            rig.write(WINDOW + QUEUED, SendEnd.More)
            rig.pair.runFor(300.milliseconds)
            assertIs<IncomingStream.ReceiveOnly>(rig.serverSide.halves.accept()).receive.stop(QuicAppErrorCode(9))
            rig.pair.runFor(300.milliseconds)
            val stream = rig.owed(Shutdown.Graceful())
            assertEquals(QUEUED.bytes, stream.notSent)
            assertEquals((WINDOW + QUEUED).bytes, stream.notSent + stream.sentNoAck + stream.acked)
        }

    @Test
    fun whatOurResetDroppedFromTheQueueIsReported() =
        onAStream { rig ->
            rig.write(WINDOW + QUEUED, SendEnd.More)
            rig.pair.runFor(300.milliseconds)
            rig.send.reset(QuicAppErrorCode(9))
            rig.pair.runFor(300.milliseconds)
            val stream = rig.owed(Shutdown.Graceful())
            assertEquals(QUEUED.bytes, stream.notSent)
            assertEquals(WINDOW.bytes, stream.acked)
        }

    @Test
    fun anEndThePeerNeverHeardOfIsReported() =
        onAStream { rig ->
            rig.write(FITS, SendEnd.More)
            rig.pair.runFor(300.milliseconds)
            rig.pair.hold(End.Client)
            launch { rig.send.closeWrite() }
            rig.pair.runFor(1.milliseconds)
            val stream = rig.owed(Shutdown.Graceful(1.seconds))
            assertEquals(FITS.bytes, stream.acked, "every byte arrived, the stream's end did not")
            assertEquals(0.bytes, stream.notSent + stream.sentNoAck)
        }

    @Test
    fun aStreamDeliveredToItsEndIsNotReported() =
        onAStream { rig ->
            rig.write(FITS, SendEnd.Finish)
            rig.pair.runFor(300.milliseconds)
            assertIs<ShutdownReport.Clean.Confirmed>(rig.closed(Shutdown.Immediate))
        }

    private class Rig(
        val pair: VirtualPair,
        val client: QuicConnection,
        val serverSide: CoreConnection,
        val send: QuicSendStream,
        scope: CoroutineScope,
    ) : CoroutineScope by scope {
        suspend fun write(
            size: Int,
            end: SendEnd,
        ) {
            var told = false
            launch { send.write(bytes(size), end).fold({ told = true }, { error("not written: $it") }) }
            pair.runUntil { told }
        }

        suspend fun closed(how: Shutdown): ShutdownReport {
            var report: ShutdownReport? = null
            launch { report = client.endedAs(how) }
            pair.runUntil { report != null }
            return checkNotNull(report)
        }

        suspend fun owed(how: Shutdown): QuicStreamUnfinished =
            assertIs<QuicUnfinished>(assertIs<ShutdownReport.Incomplete>(closed(how)).unfinished.single()).streams.single()
    }

    private fun onAStream(test: suspend CoroutineScope.(Rig) -> Unit) =
        VirtualPair.with(OPTIONS) { pair ->
            val serverSide = pair.accept()
            val client = pair.client.connection.public()
            var opened: QuicSendStream? = null
            launch { opened = client.openUni().getOrElse { error("no stream: $it") } }
            pair.runUntil { opened != null }
            test(Rig(pair, client, serverSide, checkNotNull(opened), this))
        }

    private companion object {
        const val WINDOW = 65_536
        const val QUEUED = 40_000
        const val FITS = 8_000
        val OPTIONS =
            QuicClientOptions.Default
                .withApplicationProtocols(listOf(ApplicationProtocol("test")))
                .withCertificateCheck(CertificateCheck.Skipped)
                .withFlowControl(FlowControl.Default.withInitialMaxStreamDataUni(WINDOW.bytes))

        fun bytes(size: Int) =
            BufferFactory.deterministic().allocate(size.bytes).apply {
                repeat(size) { writeByte(it.toByte()) }
                resetForRead()
            }
    }
}
