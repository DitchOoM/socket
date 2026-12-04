@file:OptIn(ExperimentalAtomicApi::class)

package com.ditchoom.socket.http3

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.codec.EncodeContext
import com.ditchoom.buffer.codec.Encoder
import com.ditchoom.buffer.flow.WritePolicy
import com.ditchoom.buffer.managed
import com.ditchoom.socket.http3.codec.WebTransportWire
import com.ditchoom.socket.quic.LentBuffer
import com.ditchoom.socket.quic.LentSend
import com.ditchoom.socket.quic.QuicAppErrorCode
import com.ditchoom.socket.quic.QuicSendStream
import com.ditchoom.socket.quic.QuicStreamId
import com.ditchoom.socket.quic.SendEnd
import com.ditchoom.socket.quic.StreamSend
import com.ditchoom.socket.quic.StreamWrite
import org.jetbrains.lincheck.LincheckAssertionError
import org.jetbrains.lincheck.datastructures.ModelCheckingOptions
import org.jetbrains.lincheck.datastructures.Operation
import org.jetbrains.lincheck.datastructures.Validate
import kotlin.concurrent.atomics.AtomicInt
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.test.Test
import kotlin.test.assertFailsWith

/**
 * A stream this side opens owes its header to its first value, and two threads may send at once. The claim, model
 * checked: **the header leaves exactly once, in front of the first value the queue took**, whichever call that was;
 * a call made while another carries it is a second sender. [FlagAfterSendHeaderLincheckTest] marks the header sent
 * after the send returns, as a flag beside the queue would, and MUST fail.
 */
class WebTransportStreamHeaderLincheckTest {
    private val queue = GatedQueue()
    private val stream: WebTransportSendStream

    init {
        val session = (testSessions().admit(QuicStreamId(0)) as SessionAdmit.Admitted).session
        val live = (session.streams.adopt(RawStream.SendOnly(queue)) as StreamAdoption.Adopted).stream
        stream = WebTransportSendStream(queue, live, HeaderDue.Owed(WebTransportWire.WT_UNI_STREAM_TYPE, 0))
    }

    // A send answers SenderBusy or not by the interleaving, which no sequential order explains: the operations answer
    // nothing, and the claim is the validation.
    @Operation
    fun sendOne() {
        stream.trySend(1, OneByte)
    }

    @Operation
    fun sendTwo() {
        stream.trySend(2, OneByte)
    }

    @Validate
    fun theHeaderLeftOnceInFrontOfTheFirstValue() = queue.checkHeaderOnce()

    @Test
    fun theHeaderLeavesOnceWhicheverSendIsFirst() {
        ModelCheckingOptions()
            .addCustomScenario {
                parallel {
                    thread {
                        actor(WebTransportStreamHeaderLincheckTest::sendOne)
                        actor(WebTransportStreamHeaderLincheckTest::sendOne)
                    }
                    thread {
                        actor(WebTransportStreamHeaderLincheckTest::sendTwo)
                        actor(WebTransportStreamHeaderLincheckTest::sendTwo)
                    }
                }
            }.threads(2)
            .actorsPerThread(2)
            // The named scenario is the race; ten random ones beside it keep the run near a minute, as each invocation
            // admits a session (fifty took 392 s and outran a gate's stall watch under load).
            .iterations(10)
            .invocationsPerIteration(500)
            .check(this::class)
    }
}

/** The header marked sent by a flag set after the send returns: a second sender between the two sends it again. MUST fail. */
class FlagAfterSendHeaderLincheckTest {
    private val queue = GatedQueue()
    private val sent = AtomicInt(0)
    private val owed = HeaderDue.Owed(WebTransportWire.WT_UNI_STREAM_TYPE, 0)

    private fun send(value: Int): StreamSend {
        if (sent.load() == 1) return queue.trySend(value, OneByte, SendEnd.More)
        val answer = queue.trySend(value, HeaderFirst(owed, OneByte), SendEnd.More)
        if (answer === StreamSend.Sent) sent.store(1)
        return answer
    }

    @Operation
    fun sendOne() {
        send(1)
    }

    @Operation
    fun sendTwo() {
        send(2)
    }

    @Validate
    fun theHeaderLeftOnceInFrontOfTheFirstValue() = queue.checkHeaderOnce()

    @Test
    fun aFlagSetAfterTheSendSendsTheHeaderTwice() {
        assertFailsWith<LincheckAssertionError> {
            ModelCheckingOptions()
                .addCustomScenario {
                    parallel {
                        thread {
                            actor(FlagAfterSendHeaderLincheckTest::sendOne)
                            actor(FlagAfterSendHeaderLincheckTest::sendOne)
                        }
                        thread {
                            actor(FlagAfterSendHeaderLincheckTest::sendTwo)
                            actor(FlagAfterSendHeaderLincheckTest::sendTwo)
                        }
                    }
                }.threads(2)
                .actorsPerThread(2)
                .iterations(10)
                .invocationsPerIteration(500)
                .check(this::class)
        }
    }
}

/** One byte, the value. */
private object OneByte : Encoder<Int> {
    override fun encode(
        buffer: com.ditchoom.buffer.WriteBuffer,
        value: Int,
        context: EncodeContext,
    ) {
        buffer.writeByte(value.toByte())
    }

    override fun sizeHint(
        value: Int,
        context: EncodeContext,
    ): Int = 1
}

/** A send queue with the core's one-sender gate, recording what each send queued. Only try-sends are made of it. */
private class GatedQueue : QuicSendStream {
    private val gate = AtomicInt(0)
    private val queued = AtomicReference<List<List<Int>>>(emptyList())

    override val id = QuicStreamId(2)
    override val writePolicy: WritePolicy = WritePolicy.UntilClosed

    override fun <T> trySend(
        value: T,
        encoder: Encoder<T>,
        end: SendEnd,
    ): StreamSend {
        if (!gate.compareAndSet(0, 1)) return StreamSend.NotSent.SenderBusy
        try {
            val encoded = BufferFactory.managed().allocate(8)
            encoder.encode(encoded, value, EncodeContext.Empty)
            encoded.resetForRead()
            val bytes = List(encoded.remaining()) { encoded.readByte().toInt() and 0xFF }
            while (true) {
                val now = queued.load()
                if (queued.compareAndSet(now, now + listOf(bytes))) break
            }
        } finally {
            gate.store(0)
        }
        return StreamSend.Sent
    }

    fun checkHeaderOnce() {
        val all = queued.load()
        if (all.isEmpty()) return
        val wire = all.flatten()
        val header = uniHeader(0)
        check(wire.take(header.size) == header) { "the first bytes are not the header: $all" }
        check(wire.drop(header.size).all { it == 1 || it == 2 }) { "the header left more than once: $all" }
        check(all.drop(1).all { it.size == 1 }) { "a later send carried the header: $all" }
    }

    override suspend fun write(
        bytes: ReadBuffer,
        end: SendEnd,
        policy: WritePolicy,
    ): StreamWrite = throw UnsupportedOperationException("try-sends only")

    override suspend fun <T> send(
        value: T,
        encoder: Encoder<T>,
        end: SendEnd,
        policy: WritePolicy,
    ): StreamWrite = throw UnsupportedOperationException("try-sends only")

    override suspend fun finish(): StreamWrite = throw UnsupportedOperationException("try-sends only")

    override fun reset(code: QuicAppErrorCode) = Unit

    override fun tryFinish(): StreamSend = throw UnsupportedOperationException("try-sends only")

    override fun lend(size: Int): LentBuffer = throw UnsupportedOperationException("try-sends only")

    override fun trySend(lent: LentBuffer): LentSend = throw UnsupportedOperationException("try-sends only")

    override fun tryFinish(lent: LentBuffer): LentSend = throw UnsupportedOperationException("try-sends only")

    override suspend fun send(
        lent: LentBuffer,
        policy: WritePolicy,
    ): LentSend = throw UnsupportedOperationException("try-sends only")

    override suspend fun sendAndFinish(
        lent: LentBuffer,
        policy: WritePolicy,
    ): LentSend = throw UnsupportedOperationException("try-sends only")
}
