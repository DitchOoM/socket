package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.WriteBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.codec.EncodeContext
import com.ditchoom.buffer.codec.Encoder
import com.ditchoom.buffer.deterministic
import com.ditchoom.outcome.getOrElse
import com.ditchoom.quic.QuicClientOptions
import com.ditchoom.quic.QuicSendStream
import com.ditchoom.quic.QuicUnfinished
import com.ditchoom.quic.SendEnd
import com.ditchoom.quic.trust.QuicCertificateCheck
import com.ditchoom.quic.tuning.FlowControl
import com.ditchoom.quic.write
import com.ditchoom.testkit.flight.recordedBlocking
import com.ditchoom.transport.Shutdown
import com.ditchoom.transport.ShutdownReport
import com.ditchoom.transport.tls.ApplicationProtocol
import kotlinx.coroutines.launch
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds

/**
 * An encoder that closes its own connection and holds its thread until it has the close's report: the report does not wait for the encoder,
 * and lists what the stream took before it. On a real core client and server on virtual time.
 */
class CloseReportFromAnEncoderVirtualTests {
    @Test
    fun anEncoderThatWaitsForItsConnectionsReportGetsItWithEveryByteTakenBefore() =
        VirtualPair.with(OPTIONS) { pair ->
            pair.accept()
            val client = pair.client.connection.public()
            var opened: QuicSendStream? = null
            launch { opened = client.openUni().getOrElse { error("no stream: $it") } }
            pair.runUntil { opened != null }
            val send = checkNotNull(opened)
            var told = false
            launch { send.write(bytes(WINDOW + QUEUED), SendEnd.More).fold({ told = true }, { error("not written: $it") }) }
            pair.runUntil { told }
            // The peer reads nothing: the window's bytes are acknowledged, the rest waits in the queue.
            pair.runFor(300.milliseconds)

            var report: ShutdownReport? = null
            val closing =
                object : Encoder<Unit> {
                    override fun encode(
                        buffer: WriteBuffer,
                        value: Unit,
                        context: EncodeContext,
                    ) {
                        recordedBlocking {
                            launch { report = client.endedAs(Shutdown.Immediate) }
                            pair.runUntil { report != null }
                        }
                        buffer.writeByte(1)
                    }
                }
            var refused = false
            launch { send.write(Unit, closing, SendEnd.More).fold({ error("written after the close") }, { refused = true }) }
            pair.runUntil { refused }

            val stream = assertIs<QuicUnfinished>(assertIs<ShutdownReport.Incomplete>(report).unfinished.single()).streams.single()
            assertEquals(QUEUED.bytes, stream.notSent)
            assertEquals(WINDOW.bytes, stream.acked)
            assertTrue(refused)
        }

    private companion object {
        const val WINDOW = 65_536
        const val QUEUED = 10_000
        val OPTIONS =
            QuicClientOptions.Default
                .withApplicationProtocols(listOf(ApplicationProtocol("test")))
                .withCertificateCheck(QuicCertificateCheck.Skipped)
                .withFlowControl(FlowControl.Default.withInitialMaxStreamDataUni(WINDOW.bytes))

        fun bytes(size: Int) =
            BufferFactory.deterministic().allocate(size.bytes).apply {
                repeat(size) { writeByte(it.toByte()) }
                resetForRead()
            }
    }
}
