@file:OptIn(ExperimentalAtomicApi::class)

package com.ditchoom.http.h3.webtransport

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.codec.EncodeContext
import com.ditchoom.buffer.codec.Encoder
import com.ditchoom.buffer.managed
import com.ditchoom.http.h3.SeamSendStream
import com.ditchoom.io.Deadline
import com.ditchoom.io.write
import com.ditchoom.quic.Bytes
import com.ditchoom.quic.NotNow
import com.ditchoom.quic.QuicAppErrorCode
import com.ditchoom.quic.QuicStreamId
import com.ditchoom.quic.SendEnd
import com.ditchoom.quic.StreamSend
import com.ditchoom.quic.StreamWrite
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
 * A stream this side opens owes its header to its first write, and two threads may write at once. The claim, model
 * checked: **the header leaves exactly once, in front of the first bytes the queue took**, whichever call that was;
 * the other call waits for its turn, so no write is refused and none is lost. [FlagAfterSendHeaderLincheckTest] marks the header sent
 * after the send returns, as a flag beside the queue would, and MUST fail.
 */
class WebTransportStreamHeaderLincheckTest {
    private val queue = GatedQueue()
    private val stream: SessionSendStream

    init {
        val session = (testSessions().admit(QuicStreamId(0)) as SessionAdmit.Admitted).session
        val live = (session.streams.adopt(RawStream.SendOnly(queue)) as StreamAdoption.Adopted).stream
        stream = SessionSendStream(queue, live, HeaderDue.Owed(WebTransportWire.WT_UNI_STREAM_TYPE, 0))
    }

    private suspend fun write(value: Int): String {
        val byte = BufferFactory.managed().allocate(1.bytes)
        byte.writeByte(value.toByte())
        byte.resetForRead()
        return stream.write(byte).fold({ "sent" }, { "refused: $it" })
    }

    @Operation
    suspend fun sendOne(): String = write(1)

    @Operation
    suspend fun sendTwo(): String = write(2)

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
        if (sent.load() == 1) return queue.tryWriteValue(value, OneByte, SendEnd.More)
        val answer = queue.tryWriteValue(value, HeaderFirst(owed, OneByte), SendEnd.More)
        if (answer === StreamSend.Queued) sent.store(1)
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

/** A send queue with the core's one-sender gate, recording what each send queued. What finds the gate taken is told so, as the core does. */
private class GatedQueue : SeamSendStream() {
    private val gate = AtomicInt(0)
    private val queued = AtomicReference<List<List<Int>>>(emptyList())

    override val id = QuicStreamId(2)
    override val writePolicy: Deadline = Deadline.UntilClosed

    override fun <T> tryWriteValue(
        value: T,
        encoder: Encoder<T>,
        end: SendEnd,
    ): StreamSend {
        if (!gate.compareAndSet(0, 1)) return NotNow.SenderBusy
        try {
            val encoded = BufferFactory.managed().allocate(8.bytes)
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
        return StreamSend.Queued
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
        policy: Deadline,
    ): StreamWrite = written(tryWriteValue(bytes, Bytes, end))

    private fun written(sent: StreamSend): StreamWrite = if (sent === StreamSend.Queued) StreamWrite.Written else NotNow.SenderBusy

    override suspend fun <T> writeValue(
        value: T,
        encoder: Encoder<T>,
        end: SendEnd,
        policy: Deadline,
    ): StreamWrite = written(tryWriteValue(value, encoder, end))

    override suspend fun writeEnd(policy: Deadline): StreamWrite = throw UnsupportedOperationException("writes only")

    override fun reset(code: QuicAppErrorCode) = Unit

    override fun tryWriteEnd(): StreamSend = throw UnsupportedOperationException("writes only")
}
