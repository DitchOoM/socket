@file:OptIn(
    com.ditchoom.sansio.ExperimentalSansIoApi::class,
    com.ditchoom.io.InternalIoApi::class,
    com.ditchoom.io.ExperimentalIoApi::class,
    ExperimentalCoroutinesApi::class,
)

package com.ditchoom.tcp

import com.ditchoom.buffer.BaseJvmBuffer
import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.managed
import com.ditchoom.buffer.unwrapFully
import com.ditchoom.io.LocalStall
import com.ditchoom.io.testkit.wait.handClock
import com.ditchoom.transport.TransportException
import com.ditchoom.transport.TransportFailure
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeoutOrNull
import java.nio.ByteBuffer
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLEngine
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/** What the record layer sends of its own (the answer to a KeyUpdate) and a message under way each have their own bound: one turn, one bound. */
class TlsTurnBoundTests {
    /** The record layer over a socket that takes a write whole in [step]; the peer's bytes come from [arrives]. */
    private class Wire(
        test: TestScope,
        step: Duration,
        answerWithin: Duration,
    ) {
        private val peer: SSLEngine = testServerTlsContext().createSSLEngine().also { it.useClientMode = false }
        private var there = ByteBuffer.allocate(0)
        val waits = ArrayList<Duration>()
        var cuts = 0
        val records: TlsRecords

        init {
            val ours = SSLContext.getInstance("TLS").apply { init(null, arrayOf(TrustAll), null) }.createSSLEngine("localhost", 443)
            ours.useClientMode = true
            handshakeEngines(ours, peer)
            records =
                TlsRecords(
                    ours,
                    rawRead = { room, _ ->
                        if (!there.hasRemaining()) awaitCancellation()
                        val n = there.remaining()
                        room.room().byteBuffer.put(there)
                        n
                    },
                    rawWrite = { from, timeout ->
                        waits += timeout
                        if (step.isPositive() && withTimeoutOrNull(timeout) { delay(step) } == null) {
                            throw TransportException(TransportFailure.Timeout.Write(timeout, LocalStall.Unsupported, bytesTaken = 1))
                        }
                        from.byteBuffer.remaining().also { from.byteBuffer.position(from.byteBuffer.limit()) }
                    },
                    clock = test.handClock(),
                    bufferFactory = BufferFactory.managed(),
                    plaintexts = plaintextsOf(BufferFactory.managed()),
                    ciphertextBytes = 64 * 1024,
                    startAnswer = { send -> test.backgroundScope.launch { send() } },
                    answerWithin = answerWithin,
                    onCut = { cuts++ },
                )
        }

        fun peerAsksForAKeyUpdate() {
            there = ByteBuffer.wrap(peer.beginAgain())
        }
    }

    private fun plain(size: Int): BaseJvmBuffer {
        val buffer = BufferFactory.managed().allocate(size.bytes).unwrapFully() as BaseJvmBuffer
        repeat(size) { buffer.writeByte(1) }
        buffer.resetForRead()
        return buffer
    }

    @Test
    fun anAnswerOwedInTheMiddleOfAMessageDoesNotTakeItsBound() =
        runTest {
            val wire = Wire(this, step = 4.seconds, answerWithin = 1000.seconds)
            val message = async { runCatching { wire.records.wrapAll(10.seconds) { seal -> repeat(5) { seal(plain(10)) } } } }
            runCurrent()
            wire.peerAsksForAKeyUpdate()
            backgroundScope.launch { wire.records.unwrap(Duration.INFINITE) }
            runCurrent()
            val passed = (message.await().exceptionOrNull() as TransportException).failure as TransportFailure.Timeout.Write
            assertEquals(10.seconds, passed.deadline)
            assertEquals(listOf(10.seconds, 6.seconds, 2.seconds), wire.waits)
            assertEquals(1, wire.cuts)
        }

    @Test
    fun anAnswerHasItsOwnBoundAndTheWriteBehindItHasWhatTheTurnLeft() =
        runTest {
            val wire = Wire(this, step = 4.seconds, answerWithin = 7.seconds)
            wire.peerAsksForAKeyUpdate()
            backgroundScope.launch { wire.records.unwrap(Duration.INFINITE) }
            runCurrent()
            assertEquals(listOf(7.seconds), wire.waits)
            assertEquals(10, wire.records.wrap(plain(10), 10.seconds).count)
            assertEquals(listOf(7.seconds, 6.seconds), wire.waits)
            assertEquals(0, wire.cuts)
        }

    /** What is sealed is given to the socket once, as a write's first record is: a record that never goes breaks the connection. */
    @Test
    fun anAnswerWithABoundOfNothingAsksTheSocketOnce() =
        runTest {
            val wire = Wire(this, step = Duration.ZERO, answerWithin = Duration.ZERO)
            wire.peerAsksForAKeyUpdate()
            backgroundScope.launch { wire.records.unwrap(Duration.INFINITE) }
            runCurrent()
            assertEquals(listOf(Duration.ZERO), wire.waits)
            assertEquals(10, wire.records.wrap(plain(10), 10.seconds).count, "the connection goes on")
            assertEquals(0, wire.cuts)
        }
}
