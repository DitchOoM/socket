@file:OptIn(ExperimentalSansIoApi::class, InternalSocketApi::class)

package com.ditchoom.socket.quic

import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.codec.Decoder
import com.ditchoom.buffer.codec.Encoder
import com.ditchoom.buffer.codec.FrameDetector
import com.ditchoom.buffer.flow.ReadPolicy
import com.ditchoom.buffer.flow.WritePolicy
import com.ditchoom.buffer.toReadBuffer
import com.ditchoom.sansio.Clock
import com.ditchoom.sansio.Driven
import com.ditchoom.sansio.End
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.Inlet
import com.ditchoom.sansio.Limits
import com.ditchoom.sansio.LinkAttempt
import com.ditchoom.sansio.Machine
import com.ditchoom.sansio.MachineFactory
import com.ditchoom.sansio.Mark
import com.ditchoom.sansio.Nanos
import com.ditchoom.sansio.Next
import com.ditchoom.sansio.Outlet
import com.ditchoom.sansio.PeerReason
import com.ditchoom.sansio.Reconnect
import com.ditchoom.sansio.ResetCode
import com.ditchoom.sansio.Session
import com.ditchoom.sansio.Transport
import com.ditchoom.sansio.Want
import com.ditchoom.socket.InternalSocketApi
import com.ditchoom.socket.LocalStall
import com.ditchoom.socket.sansio.MonotonicClock
import com.ditchoom.socket.sansio.pumpSession
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.time.Duration.Companion.seconds

/**
 * The QUIC stream adapter under the pump, over a scripted stream: FIN both ways, the peer's RESET_STREAM and its code,
 * our abort as RESET_STREAM + STOP_SENDING, `Want.stop` as STOP_SENDING, and a connection's end in QUIC's codes.
 */
class QuicStreamTransportTests {
    @Test
    fun bytesBothWaysThenFinBothWaysEndsByPeerFinished() =
        runQuicTest {
            val stream = ScriptedStream()
            val run = start(stream, say = "hello")
            stream.arrive("wor")
            stream.arrive("ld")
            stream.arrive(ScopedRead.End.PeerFinished)
            val end = run.end()
            assertIs<End.ByPeer.Finished<*>>(end)
            assertEquals("world", run.recorder.text.toString())
            assertEquals("hello", stream.sent.toString())
            assertEquals(1, stream.finishes, "our Mark.Finished became one FIN")
            assertEquals(0, stream.resets.size)
        }

    @Test
    fun thePeersResetEndsTheLinkWithItsCode() =
        runQuicTest {
            val stream = ScriptedStream()
            val run = start(stream, say = "")
            stream.arrive(ScopedRead.End.PeerReset(QuicAppErrorCode(0x33)))
            val end = run.end()
            assertIs<End.ByPeer.Reset<*>>(end)
            assertEquals(QuicAppErrorCode(0x33), end.code)
            assertEquals(listOf(0L), stream.resets.map { it.value }, "our open direction is reset when the link closes")
        }

    @Test
    fun anAbortResetsAndStopsTheStreamWithTheMachinesCode() =
        runQuicTest {
            val stream = ScriptedStream()
            val run = start(stream, say = "")
            stream.arrive("!abort")
            val end = run.end()
            assertIs<End.ByUs.Reset<*>>(end)
            assertEquals(ResetCode(7), end.code)
            assertEquals(listOf(7L), stream.resets.map { it.value }, "RESET_STREAM once, with the machine's code")
            assertEquals(listOf(7L), stream.stops.map { it.value }, "STOP_SENDING once, with the machine's code")
        }

    @Test
    fun wantStopSendsStopSendingAndTheLinkEndsWhenWeFinish() =
        runQuicTest {
            val stream = ScriptedStream()
            val run = start(stream, say = "")
            stream.arrive("a!stop")
            val end = run.end()
            assertIs<End.ByPeer.Finished<*>>(end, "stopped, then our FIN: the link is done both ways")
            assertEquals(listOf(9L), stream.stops.map { it.value })
            assertEquals("a!stop", run.recorder.text.toString())
        }

    @Test
    fun aConnectionThePeerClosedEndsInQuicsCodesWithItsReason() =
        runQuicTest {
            val stream = ScriptedStream()
            val run = start(stream, say = "")
            stream.arrive(ScopedRead.End.ConnectionEnded(QuicConnectionEnd.ByASide.ByPeerApplication(QuicAppErrorCode(5), "bye")))
            val end = run.end()
            assertIs<End.ByPeer.Finished<*>>(end)
            assertEquals(QuicAppErrorCode(5), end.code)
            assertEquals("bye", (end.reason as PeerReason.Text).text())
            assertIs<End.Failed.Link.Lost>(connectionEnd(QuicConnectionEnd.Network.Lost), "a lost path is a lost link")
            assertIs<End.Failed.Link.Lost>(
                connectionEnd(QuicConnectionEnd.TimedOut.Idle(LocalStall.Unsupported)),
                "an idle timeout is a lost link",
            )
        }

    // ── fixture ────────────────────────────────────────────────────────────────────────────────────────────────────

    private class Run(
        val recorder: Recorder,
        private val done: kotlinx.coroutines.Deferred<End<*>>,
    ) {
        suspend fun end(): End<*> = withContext(Dispatchers.Default) { withTimeout(10.seconds) { done.await() } }
    }

    private fun kotlinx.coroutines.CoroutineScope.start(
        stream: ScriptedStream,
        say: String,
    ): Run {
        val recorder = Recorder(say)
        val factory =
            object : MachineFactory<Any> {
                override fun machine(
                    session: Session<Any>,
                    link: LinkAttempt<Any>,
                ): Machine = recorder

                override fun verdict(end: End<*>): End<Any> = end as End<Any>
            }
        val session = Session(factory, Limits.Default, Reconnect.Never)
        val transport =
            object : Transport {
                override val clock: Clock get() = MonotonicClock

                override suspend fun run(session: Driven): End<*> =
                    pumpSession(QuicStreamLink(stream), session, clock, Limits.Default, 1024)
            }
        val done = async(Dispatchers.Default) { session.runOn(transport).last }
        return Run(recorder, done)
    }

    /** Writes [say] once, records what arrives, stops on `!stop`, aborts on `!abort`, finishes after the peer or a stop. */
    private class Recorder(
        private var say: String,
    ) : Machine {
        val text = StringBuilder()
        private var abort = false
        private var finish = false
        private var finished = false

        override fun onBytes(
            input: Inlet,
            mark: Mark,
            now: Nanos,
        ): Want {
            val b = input.bytes
            text.append(b.readString(b.remaining()))
            if (mark == Mark.Finished) finish = true
            if (text.endsWith("!abort")) abort = true
            if (text.endsWith("!stop")) {
                finish = true
                return Want.stop(ResetCode(9))
            }
            return Want.More
        }

        override fun onFlush(
            out: Outlet,
            now: Nanos,
        ): Next {
            if (abort) return Next.abort(ResetCode(7))
            if (say.isNotEmpty()) {
                out.buffer().writeString(say)
                say = ""
            }
            if (finish && !finished) {
                finished = true
                out.cut(Mark.Finished)
            }
            return Next.Idle
        }

        override fun onEnd(
            end: End<*>,
            now: Nanos,
        ) = Unit
    }
}

/** A bidirectional stream whose arrivals the test scripts, recording what the adapter sends, finishes, resets and stops. */
internal class ScriptedStream : QuicStream {
    private val arrivals = Channel<Any>(Channel.UNLIMITED)
    private var kept: ReadBuffer = ReadBuffer.EMPTY_BUFFER
    val sent = StringBuilder()
    var finishes = 0
    val resets = ArrayList<QuicAppErrorCode>()
    val stops = ArrayList<QuicAppErrorCode>()
    private val stopped = CompletableDeferred<Unit>()

    fun arrive(text: String) {
        arrivals.trySend(text.toReadBuffer())
    }

    fun arrive(end: ScopedRead.NoData) {
        arrivals.trySend(end)
    }

    override val id: QuicStreamId = QuicStreamId(0)

    override val send: QuicSendStream =
        object : QuicSendStream {
            override val id: QuicStreamId get() = this@ScriptedStream.id
            override val writePolicy: WritePolicy get() = WritePolicy.UntilClosed

            override suspend fun write(
                bytes: ReadBuffer,
                end: SendEnd,
                policy: WritePolicy,
            ): StreamWrite {
                val view = bytes.slice()
                sent.append(view.readString(view.remaining()))
                return StreamWrite.Written
            }

            override fun <T> trySend(
                value: T,
                encoder: Encoder<T>,
                end: SendEnd,
            ): StreamSend = throw UnsupportedOperationException()

            override suspend fun <T> send(
                value: T,
                encoder: Encoder<T>,
                end: SendEnd,
                policy: WritePolicy,
            ): StreamWrite = throw UnsupportedOperationException()

            override suspend fun finish(): StreamWrite {
                finishes++
                return StreamWrite.Written
            }

            override fun reset(code: QuicAppErrorCode) {
                resets += code
            }

            override fun tryFinish(): StreamSend = throw UnsupportedOperationException()
        }

    override val receive: QuicReceiveStream =
        object : QuicReceiveStream {
            override val id: QuicStreamId get() = this@ScriptedStream.id
            override val readPolicy: ReadPolicy get() = ReadPolicy.UntilClosed
            override val origin: QuicStreamOrigin get() = QuicStreamOrigin.Confirmed

            override fun markReplaySafe() = Unit

            override suspend fun readNext(policy: ReadPolicy): Any = throw UnsupportedOperationException()

            override fun readDone(bytes: ReadBuffer) = Unit

            override suspend fun readNextKeeping(
                policy: ReadPolicy,
                atLeast: ReadAtLeast,
            ): Any {
                if (stopped.isCompleted) throw QuicStreamClosedException(0, QuicStreamSide.Read)
                if (kept.hasRemaining()) return kept
                val next =
                    kotlinx.coroutines.selects.select<Any> {
                        arrivals.onReceive { it }
                        stopped.onAwait { STOP }
                    }
                if (next === STOP) throw QuicStreamClosedException(0, QuicStreamSide.Read)
                if (next is ReadBuffer) kept = next
                return next
            }

            override fun readKept(bytes: ReadBuffer) {
                kept = bytes
            }

            override suspend fun <T> receiveNext(
                decoder: Decoder<T>,
                framing: FrameDetector,
                maxFrameBytes: Int,
                policy: ReadPolicy,
            ): NextFrame<T> = throw UnsupportedOperationException()

            override fun receiveDone() = Unit

            override fun stop(code: QuicAppErrorCode) {
                stops += code
                stopped.complete(Unit)
            }

            override fun receive(receiver: QuicStreamReceiver): StreamReceive = throw UnsupportedOperationException()
        }

    private companion object {
        val STOP = Any()
    }
}
