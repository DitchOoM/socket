@file:OptIn(InternalSocketApi::class, ExperimentalSansIoApi::class, EngineApi::class)

package com.ditchoom.quic

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.ByteCount
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.codec.Encoder
import com.ditchoom.buffer.managed
import com.ditchoom.buffer.pool.ByteSegments
import com.ditchoom.buffer.pool.ChainedWriteBuffer
import com.ditchoom.buffer.readText
import com.ditchoom.buffer.toReadBuffer
import com.ditchoom.buffer.writeText
import com.ditchoom.io.Arrival
import com.ditchoom.io.BidiStreams
import com.ditchoom.io.Deadline
import com.ditchoom.io.InPlaceReads
import com.ditchoom.io.LocalStall
import com.ditchoom.io.MonotonicClock
import com.ditchoom.io.ScopedReads
import com.ditchoom.io.StreamOpen
import com.ditchoom.io.StreamsTransport
import com.ditchoom.outcome.End
import com.ditchoom.outcome.EndCode
import com.ditchoom.outcome.Failure
import com.ditchoom.outcome.FailureKind
import com.ditchoom.outcome.LossKind
import com.ditchoom.outcome.Outcome
import com.ditchoom.outcome.PeerReason
import com.ditchoom.outcome.RawCode
import com.ditchoom.outcome.Retry
import com.ditchoom.outcome.TransferFailed
import com.ditchoom.outcome.TrySendFailed
import com.ditchoom.outcome.retry
import com.ditchoom.sansio.EngineApi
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
import com.ditchoom.sansio.Reconnect
import com.ditchoom.sansio.Session
import com.ditchoom.sansio.Want
import com.ditchoom.testkit.flight.recordedTest
import com.ditchoom.testkit.testTimeScale
import com.ditchoom.transport.InternalSocketApi
import com.ditchoom.transport.PeerCertificateRejection
import com.ditchoom.transport.ScopedReads
import com.ditchoom.transport.TrustFailure
import com.ditchoom.transport.tls.ApplicationProtocol
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.test.TestResult
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertSame
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/**
 * The QUIC stream adapter under the pump, over a scripted stream: FIN both ways, the peer's RESET_STREAM and its code,
 * our abort as RESET_STREAM + STOP_SENDING, `Want.stop` as STOP_SENDING, and a connection's end in QUIC's codes.
 */
class QuicStreamTransportTests {
    @Test
    fun bytesBothWaysThenFinBothWaysEndsPeerFinished() =
        transportTest {
            val stream = ScriptedStream()
            val run = start(stream, say = "hello")
            stream.arrive("wor")
            stream.arrive("ld")
            stream.arrive(ScopedRead.End.PeerFinished)
            val end = run.end()
            assertIs<End.PeerFinished>(end)
            assertEquals("world", run.recorder.text.toString())
            assertEquals("hello", stream.sent.toString())
            assertEquals(1, stream.finishes, "our Mark.Finished became one FIN")
            assertEquals(0, stream.resets.size)
        }

    @Test
    fun thePeersResetEndsTheLinkWithItsCode() =
        transportTest {
            val stream = ScriptedStream()
            val run = start(stream, say = "")
            stream.arrive(ScopedRead.End.PeerReset(QuicAppErrorCode(0x33)))
            val end = run.end()
            assertIs<End.PeerReset>(end)
            assertEquals(QuicAppErrorCode(0x33), end.code)
            assertEquals(listOf(0L), stream.resets.map { it.value }, "our open direction is reset when the link closes")
        }

    @Test
    fun anAbortResetsAndStopsTheStreamWithTheMachinesCode() =
        transportTest {
            val stream = ScriptedStream()
            val run = start(stream, say = "")
            stream.arrive("!abort")
            val end = run.end()
            assertIs<End.WeReset>(end)
            assertEquals(RawCode(7), end.code)
            assertEquals(listOf(7L), stream.resets.map { it.value }, "RESET_STREAM once, with the machine's code")
            assertEquals(listOf(7L), stream.stops.map { it.value }, "STOP_SENDING once, with the machine's code")
        }

    @Test
    fun wantStopSendsStopSendingAndTheLinkEndsWhenWeFinish() =
        transportTest {
            val stream = ScriptedStream()
            val run = start(stream, say = "")
            stream.arrive("a!stop")
            val end = run.end()
            assertIs<End.PeerFinished>(end, "stopped, then our FIN: the link is done both ways")
            assertEquals(listOf(9L), stream.stops.map { it.value })
            assertEquals("a!stop", run.recorder.text.toString())
        }

    @Test
    fun aConnectionThePeerClosedEndsInQuicsCodesWithItsReason() =
        transportTest {
            val stream = ScriptedStream()
            val run = start(stream, say = "")
            stream.arrive(ScopedRead.End.ConnectionEnded(QuicConnectionEnd.Closed.ByPeer.App(QuicAppErrorCode(5), "bye")))
            val end = run.end()
            assertIs<End.PeerClosed>(end)
            assertEquals(QuicAppErrorCode(5), end.code)
            assertEquals("bye", (end.reason as PeerReason.Text).text)
            assertIs<End.Lost>(
                connectionEnd(
                    AGREED,
                    QuicConnectionEnd.Network.Gone.NoNetwork
                        .asEnd(),
                ),
                "a lost path is a lost link",
            )
            assertIs<End.Lost>(
                connectionEnd(AGREED, QuicConnectionEnd.TimedOut.Idle(LocalStall.Unsupported).asEnd()),
                "an idle timeout is a lost link",
            )
        }

    /** A stream on a connection whose server was not trusted never opens: a session on it goes to the slower pace, any other lost handshake does not. */
    @Test
    fun aConnectionWhoseServerWasNotTrustedIsNotTriedAgainSoon() {
        val refused = QuicConnectionEnd.Refused.Certificate.Theirs(TrustFailure.Chain(PeerCertificateRejection.NoPeerCertificate))
        val never = assertIs<QuicConnectionNeverMade>(connectionEnd(AGREED, refused.asEnd()))
        assertEquals<FailureKind>(FailureKind.notSecure, never.kind)
        val unanswered = End.Lost(LossKind.HandshakeUnanswered)
        assertEquals<Retry>(
            Retry.Soon,
            assertIs<QuicConnectionNeverMade>(connectionEnd(AGREED, unanswered)).kind.retry,
        )
    }

    @Test
    fun aConnectionOurOwnCodeThrewOnEndsWithThatThrowableNeverALoss() =
        transportTest {
            val planted = IllegalStateException("planted in connection work")
            val stream = ScriptedStream()
            val run = start(stream, say = "")
            stream.arrive(ScopedRead.End.ConnectionEnded(QuicConnectionEnd.Crashed(planted)))
            assertSame(planted, assertIs<End.Threw>(run.end(), "our bug is not a lost link").cause)
            val loop = IllegalStateException("planted in the loop")
            assertSame(loop, assertIs<End.Threw>(connectionEnd(AGREED, QuicConnectionEnd.Crashed(loop).asEnd())).cause)
            val caller = IllegalStateException("planted in a caller")
            assertSame(caller, assertIs<End.Threw>(connectionEnd(AGREED, QuicConnectionEnd.Crashed(caller).asEnd())).cause)
            // The peer breaking the protocol stays the peer's end.
            val violated =
                connectionEnd(
                    AGREED,
                    QuicConnectionEnd.Closed.ByPeer
                        .Protocol(QuicError.ProtocolViolation)
                        .asEnd(),
                )
            assertEquals(QuicErrorCode(QuicError.ProtocolViolation), assertIs<End.PeerClosed>(violated).code)
        }

    // ── fixture ────────────────────────────────────────────────────────────────────────────────────────────────────

    private class Run(
        val recorder: Recorder,
        private val done: kotlinx.coroutines.Deferred<Failure>,
    ) {
        suspend fun end(): Failure = withContext(Dispatchers.Default) { withTimeout(10.seconds) { done.await() } }
    }

    private fun kotlinx.coroutines.CoroutineScope.start(
        stream: ScriptedStream,
        say: String,
    ): Run {
        val recorder = Recorder(say)
        val factory =
            object : MachineFactory {
                override fun machine(
                    session: Session,
                    link: LinkAttempt,
                ): Machine = recorder

                override fun verdict(end: Failure): Failure = end
            }
        val session = Session(factory, Limits.Default, Reconnect.Never)
        val transport =
            object : StreamsTransport<QuicAppErrorCode, QuicStream>(OneStream(stream), MonotonicClock) {
                override val memory: BufferFactory = BufferFactory.managed()

                override fun codeOf(code: EndCode): QuicAppErrorCode = code.app()
            }
        val done = async(Dispatchers.Default) { session.runOn(transport).last }
        return Run(recorder, done)
    }

    /** A connection whose one stream is [stream]. */
    private class OneStream(
        private val stream: QuicStream,
    ) : BidiStreams<QuicStream> {
        override suspend fun open(wait: Deadline): StreamOpen<QuicStream> = StreamOpen.Opened(stream)

        override suspend fun acceptEach(each: suspend (Arrival<QuicStream>) -> Unit): End = End.WeFinished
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
            text.append(b.readText(b.remaining()))
            if (mark == Mark.Finished) finish = true
            if (text.endsWith("!abort")) abort = true
            if (text.endsWith("!stop")) {
                finish = true
                return Want.stop(RawCode(9))
            }
            return Want.More
        }

        override fun onFlush(
            out: Outlet,
            now: Nanos,
        ): Next {
            if (abort) return Next.abort(RawCode(7))
            if (say.isNotEmpty()) {
                out.buffer().writeText(say)
                say = ""
            }
            if (finish && !finished) {
                finished = true
                out.cut(Mark.Finished)
            }
            return Next.Idle
        }

        override fun onEnd(
            end: Failure,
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
        object : QuicSends(), QuicSendStream {
            override val memory: BufferFactory = BufferFactory.managed()

            override val id: QuicStreamId get() = this@ScriptedStream.id
            override val writePolicy: Deadline get() = Deadline.UntilClosed
            override val scopedSends: QuicSends get() = this
            override val seam: QuicSendSeam get() = throw UnsupportedOperationException()

            override fun chain(): ChainedWriteBuffer = throw UnsupportedOperationException()

            override fun turnDue(): Boolean = false

            override suspend fun giveTurn() = Unit

            override fun sendNow(
                bytes: ReadBuffer,
                end: SendEnd,
            ): Any {
                this@ScriptedStream.sent.append(bytes.readText(bytes.remaining()))
                return Unit
            }

            override suspend fun sendWaiting(
                now: Any,
                bytes: ReadBuffer,
                end: SendEnd,
                policy: Deadline,
            ): Any = throw UnsupportedOperationException()

            override suspend fun sendRunsWaiting(
                now: Any,
                segments: ByteSegments,
                policy: Deadline,
            ): Any = throw UnsupportedOperationException()

            override fun <T> valueNow(
                value: T,
                encoder: Encoder<T>,
                end: SendEnd,
            ): Any = throw UnsupportedOperationException()

            override suspend fun <T> valueWaiting(
                value: T,
                encoder: Encoder<T>,
                end: SendEnd,
                policy: Deadline,
            ): Any = throw UnsupportedOperationException()

            override fun <T> trySend(
                value: T,
                encoder: Encoder<T>,
                end: SendEnd,
            ): Outcome<Unit, TrySendFailed> = throw UnsupportedOperationException()

            override suspend fun awaitRoom(policy: Deadline): Outcome<Unit, TransferFailed> = throw UnsupportedOperationException()

            override suspend fun closeWrite(): Outcome<Unit, TransferFailed> {
                this@ScriptedStream.finishes++
                return Outcome.Ok
            }

            override fun reset(code: QuicAppErrorCode) {
                this@ScriptedStream.resets += code
            }

            override fun reprioritize(priority: StreamPriority) = Unit

            override fun tryFinish(): Outcome<Unit, TrySendFailed> = throw UnsupportedOperationException()
        }

    override val receive: QuicReceiveStream =
        object : InPlaceReads<Any>(), QuicReceiveStream {
            override val id: QuicStreamId get() = this@ScriptedStream.id
            override val readPolicy: Deadline get() = Deadline.UntilClosed
            override val scopedReads: ScopedReads get() = this
            override val seam: QuicReadSeam get() = throw UnsupportedOperationException()
            override val mostBytes: ByteCount get() = (1 shl 16).bytes
            override val clock: com.ditchoom.sansio.Clock get() = com.ditchoom.io.MonotonicClock

            override suspend fun ask(
                atLeast: Int,
                wait: Duration,
            ): Any {
                if (this@ScriptedStream.kept.hasRemaining()) return this@ScriptedStream.kept
                val next =
                    kotlinx.coroutines.selects.select<Any> {
                        this@ScriptedStream.arrivals.onReceive { it }
                        this@ScriptedStream.stopped.onAwait { STOP }
                    }
                if (next is ReadBuffer) this@ScriptedStream.kept = next
                return next
            }

            override fun settle(asked: Any): Any =
                when (asked) {
                    is ScopedRead.End -> asked.asEnd()
                    STOP -> End.WeClosed(this@ScriptedStream.stops.last())
                    else -> asked
                }

            override fun giveBack(
                bytes: ReadBuffer,
                need: Int,
            ) {
                this@ScriptedStream.kept = bytes
            }

            override fun unreadable() = Unit

            override fun stop(code: QuicAppErrorCode) {
                this@ScriptedStream.stops += code
                weEnded(End.WeClosed(code))
                this@ScriptedStream.stopped.complete(Unit)
            }

            override fun receive(receiver: QuicStreamReceiver): StreamReceive = throw UnsupportedOperationException()
        }

    private companion object {
        val STOP = Any()
    }
}

/** The protocol the scripted connections agreed on. */
private val AGREED = ApplicationProtocol("test")

/** A test body on `Dispatchers.Default` in real time, bounded and recorded. [recordedTest]'s own budget outlasts the body's. */
private fun transportTest(block: suspend CoroutineScope.() -> Unit): TestResult {
    val deadline = 15.seconds * testTimeScale()
    return recordedTest(timeout = deadline * 2) {
        withContext(Dispatchers.Default) { withTimeout(deadline) { block() } }
    }
}
