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
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeoutOrNull
import javax.net.ssl.SSLContext
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/** A write over TLS has one bound for all the records it makes and all the steps each takes to the socket. */
class TlsWriteBoundTests {
    /** The record layer over a socket that takes at most [most] bytes a step, each step in [step]. */
    private class SlowSocket(
        test: TestScope,
        private val step: Duration,
        private val most: Int = Int.MAX_VALUE,
    ) {
        val waits = ArrayList<Duration>()
        var taken = 0
        var cuts = 0
        val records: TlsRecords

        init {
            val ours = SSLContext.getInstance("TLS").apply { init(null, arrayOf(TrustAll), null) }.createSSLEngine("localhost", 443)
            ours.useClientMode = true
            handshakeEngines(ours, testServerTlsContext().createSSLEngine().also { it.useClientMode = false })
            records =
                TlsRecords(
                    ours,
                    rawRead = { _, _ -> error("nothing is read here") },
                    rawWrite = { from, timeout ->
                        waits += timeout
                        withTimeoutOrNull(timeout) { delay(step) }
                            ?: throw TransportException(TransportFailure.Timeout.Write(timeout, LocalStall.Unsupported, bytesTaken = 1))
                        val n = minOf(most, from.byteBuffer.remaining())
                        from.byteBuffer.position(from.byteBuffer.position() + n)
                        n.also { taken += it }
                    },
                    clock = test.handClock(),
                    bufferFactory = BufferFactory.managed(),
                    plaintexts = plaintextsOf(BufferFactory.managed()),
                    ciphertextBytes = 64 * 1024,
                    answerWithin = Duration.INFINITE,
                    onCut = { cuts++ },
                )
        }
    }

    private fun plain(size: Int): BaseJvmBuffer {
        val buffer = BufferFactory.managed().allocate(size.bytes).unwrapFully() as BaseJvmBuffer
        repeat(size) { buffer.writeByte(1) }
        buffer.resetForRead()
        return buffer
    }

    private suspend fun passes(
        bound: Duration,
        write: suspend () -> Unit,
    ): Long {
        val passed = assertFailsWith<TransportException> { write() }.failure as TransportFailure.Timeout.Write
        assertEquals(bound, passed.deadline, "the bound the caller asked for")
        return passed.bytesTaken
    }

    @Test
    fun aWriteOfManyRecordsEndsAtItsBound() =
        runTest {
            val socket = SlowSocket(this, step = 4.seconds)
            val taken = passes(10.seconds) { socket.records.wrap(plain(5 * RECORD), 10.seconds) }
            assertTrue(taken in 2L * RECORD..3L * RECORD, "two records are out and a part of the third, and the answer is $taken")
            assertEquals(10_000, currentTime)
            assertEquals(listOf(10.seconds, 6.seconds, 2.seconds), socket.waits)
            assertEquals(1, socket.cuts, "a part of the write went: the connection cannot go on")
        }

    @Test
    fun aRecordTakenAFewBytesAtATimeEndsAtTheBoundOfItsWrite() =
        runTest {
            val socket = SlowSocket(this, step = 1.seconds, most = 1)
            assertEquals(100, passes(10.seconds) { socket.records.wrap(plain(100), 10.seconds) })
            assertEquals(10_000, currentTime)
            assertEquals(9, socket.taken, "the tenth step was not over when the bound was")
        }

    @Test
    fun aMessageOfSeveralPiecesHasOneBound() =
        runTest {
            val socket = SlowSocket(this, step = 4.seconds)
            passes(10.seconds) { socket.records.wrapAll(10.seconds) { seal -> repeat(5) { seal(plain(10)) } } }.let { }
            assertEquals(10_000, currentTime)
        }

    /** The wait for the write ahead is a part of the bound, and the caller is told the bound it asked for. */
    @Test
    fun aWriteThatWaitedForItsTurnHasWhatIsLeft() =
        runTest {
            val socket = SlowSocket(this, step = 4.seconds)
            val ahead = async { socket.records.wrap(plain(10), Duration.INFINITE) }
            runCurrent()
            passes(10.seconds) { socket.records.wrap(plain(3 * RECORD), 10.seconds) }.let { }
            assertEquals(10_000, currentTime)
            assertEquals(10, ahead.await().count)
            assertEquals(listOf(Duration.INFINITE, 6.seconds, 2.seconds), socket.waits)
        }

    @Test
    fun eachWriteHasABoundOfItsOwnAndOneWithoutABoundHasNone() =
        runTest {
            val socket = SlowSocket(this, step = 4.seconds)
            repeat(3) { assertEquals(10, socket.records.wrap(plain(10), 5.seconds).count) }
            assertEquals(5 * RECORD, socket.records.wrap(plain(5 * RECORD), Duration.INFINITE).count)
            assertEquals(CloseNotifyEnd.Sent, socket.records.sendCloseNotify(5.seconds))
            assertEquals(socket.waits.size * 4_000L, currentTime)
            assertTrue(socket.waits.size > 3 + 5, "${socket.waits.size} steps")
            assertEquals(0, socket.cuts)
        }

    /** A bound of nothing is still given to the first step whole: what the socket takes at once, it takes. */
    @Test
    fun aBoundOfNothingAsksTheSocketOnce() =
        runTest {
            val socket = SlowSocket(this, step = 1.milliseconds)
            passes(Duration.ZERO) { socket.records.wrap(plain(10), Duration.ZERO) }.let { }
            assertEquals(listOf(Duration.ZERO), socket.waits)
        }

    private companion object {
        /** The most plaintext one record holds. */
        const val RECORD = 16 * 1024
    }
}
