package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.deterministic
import com.ditchoom.outcome.End
import com.ditchoom.outcome.Failure
import com.ditchoom.outcome.getOrElse
import com.ditchoom.quic.QuicClientOptions
import com.ditchoom.quic.QuicCloseException
import com.ditchoom.quic.QuicConnection
import com.ditchoom.quic.QuicSendStream
import com.ditchoom.quic.QuicUnfinished
import com.ditchoom.quic.SendEnd
import com.ditchoom.quic.getOrElse
import com.ditchoom.quic.quiche.ScopedReadResult
import com.ditchoom.quic.quiche.read
import com.ditchoom.quic.tuning.FlowControl
import com.ditchoom.quic.write
import com.ditchoom.transport.Shutdown
import com.ditchoom.transport.ShutdownReport
import com.ditchoom.transport.tls.ApplicationProtocol
import com.ditchoom.transport.tls.CertificateCheck
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * What a write was told is taken, and its stream's queue still holds because the peer reads nothing: a graceful close delivers it, and
 * a close that does not says how much was lost. On a real core client and server on virtual time, over a window that is full.
 */
class GracefulCloseDeliversTheQueueVirtualTests {
    @Test
    fun aGracefulCloseDeliversWhatTheQueueHeldAndRefusesAWriteAfterIt() =
        onAFullWindow { rig ->
            var report: ShutdownReport? = null
            launch { report = rig.client.close() }
            rig.pair.runUntil {
                rig.pair.client.connection
                    .closePoint() is ClosePoint.Past
            }
            var refused: Failure? = null
            launch { rig.send.write(bytes(1), SendEnd.More).fold({ }, { refused = it }) }
            rig.pair.runFor(1.milliseconds)
            assertIs<End>(refused, "a write after the close is told of the end")
            rig.reads.complete(Unit)
            rig.pair.runUntil { report != null }
            rig.pair.runUntil { rig.serverSide.end() is EdgeEnd.Ended }

            assertEquals(WRITTEN.toLong(), rig.got, "every byte the write took, and none of the one after the close")
            assertIs<ShutdownReport.Clean.Confirmed>(report)
        }

    @Test
    fun aFinishThatWaitsWhenTheConnectionClosesGracefullyStillGoes() =
        onAFullWindow { rig ->
            var answer: String? = null
            launch { answer = rig.send.closeWrite().fold({ "finished" }, { "$it" }) }
            rig.pair.runFor(100.milliseconds)
            assertNull(answer, "the finish waits for the bytes before it")
            var report: ShutdownReport? = null
            launch { report = rig.client.close() }
            rig.pair.runFor(1.milliseconds)
            rig.reads.complete(Unit)
            rig.pair.runUntil { report != null }

            assertEquals("finished", answer)
            assertEquals(WRITTEN.toLong(), rig.got)
            assertTrue(rig.finished, "the peer read our FIN")
            assertIs<ShutdownReport.Clean.Confirmed>(report)
        }

    @Test
    fun aGracefulCloseWhoseLimitPassesCountsWhatTheQueueStillHeld() = countsTheQueue(Shutdown.Graceful(1.seconds))

    @Test
    fun anImmediateCloseCountsWhatTheQueueHeld() = countsTheQueue(Shutdown.Immediate)

    private fun countsTheQueue(how: Shutdown) =
        onAFullWindow { rig ->
            var report: ShutdownReport? = null
            launch { report = rig.client.endedAs(how) }
            rig.pair.runUntil { report != null }

            val stream =
                assertIs<QuicUnfinished>(assertIs<ShutdownReport.Incomplete>(report).unfinished.single())
                    .streams
                    .single()
            assertEquals(QUEUED.bytes, stream.notSent, "what waited in the stream's queue never left")
            assertEquals(WRITTEN.bytes, stream.notSent + stream.sentNoAck + stream.acked, "every byte the write took is accounted for")
        }

    private class Rig(
        val pair: VirtualPair,
        val client: QuicConnection,
        val serverSide: CoreConnection,
        val send: QuicSendStream,
        val reads: CompletableDeferred<Unit>,
    ) {
        var got = 0L
        var finished = false
    }

    /** [test] with one stream whose write returned with [QUEUED] bytes in the queue, behind the window the peer does not open. */
    private fun onAFullWindow(test: suspend CoroutineScope.(Rig) -> Unit) =
        VirtualPair.with(OPTIONS) { pair ->
            val serverSide = pair.accept()
            val client = pair.client.connection.public()
            var opened: QuicSendStream? = null
            launch {
                val (send, _) = client.open().getOrElse { error("no stream: $it") }
                send.write(bytes(WRITTEN), SendEnd.More).fold({ }, { error("not written: $it") })
                opened = send
            }
            pair.runUntil { opened != null }
            val rig = Rig(pair, client, serverSide, checkNotNull(opened), CompletableDeferred())
            val reading =
                launch {
                    val stream = serverSide.acceptStream()
                    rig.reads.await()
                    try {
                        while (stream.read(1.hours) { rig.got += it.remaining() } is ScopedReadResult.Data<*>) Unit
                        rig.finished = true
                    } catch (ended: QuicCloseException) {
                        // The close came with no FIN before it.
                    }
                }
            pair.runFor(300.milliseconds)
            test(rig)
            reading.cancel()
        }

    private companion object {
        const val WINDOW = 65_536
        const val QUEUED = 40_000
        const val WRITTEN = WINDOW + QUEUED
        val OPTIONS =
            QuicClientOptions.Default
                .withApplicationProtocols(listOf(ApplicationProtocol("test")))
                .withCertificateCheck(CertificateCheck.Skipped)
                .withFlowControl(
                    FlowControl.Default
                        .withInitialMaxStreamDataBidiLocal(WINDOW.bytes)
                        .withInitialMaxStreamDataBidiRemote(WINDOW.bytes),
                )

        fun bytes(size: Int) =
            BufferFactory.deterministic().allocate(size.bytes).apply {
                repeat(size) { writeByte(it.toByte()) }
                resetForRead()
            }
    }
}
