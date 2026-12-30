@file:OptIn(
    com.ditchoom.sansio.ExperimentalSansIoApi::class,
    com.ditchoom.io.InternalIoApi::class,
    com.ditchoom.io.ExperimentalIoApi::class,
    ExperimentalCoroutinesApi::class,
)

package com.ditchoom.tcp

import com.ditchoom.buffer.BaseJvmBuffer
import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.managed
import com.ditchoom.buffer.unwrapFully
import com.ditchoom.io.chunk.GatherSink
import com.ditchoom.io.chunk.GatherStart
import com.ditchoom.io.chunk.PackingWriter
import com.ditchoom.io.chunk.PendingWrite
import com.ditchoom.io.testkit.wait.handClock
import com.ditchoom.transport.TransportException
import com.ditchoom.transport.TransportFailure
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import javax.net.ssl.SSLContext
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * One rule for the bound of a write, on plain TCP and over TLS, side by side: whatever the bound, even none, a write sends all the socket takes
 * at once, and waits only for what it holds back, within what is left of the bound; a bound that passed while the write waited for its turn
 * sends nothing, and the connection goes on. Over TLS the records of one write are the steps of it.
 */
class WriteBoundRuleTests {
    /** A sink that takes a gather at once, or holds it until [finishHeld]. */
    private class Sink : GatherSink {
        lateinit var writer: PackingWriter
        var holds = false
        private var heldBytes = 0L
        var sent = 0L
        val held = CompletableDeferred<Unit>()
        override var start = GatherStart.Now

        override fun gather(
            first: PendingWrite,
            count: Int,
        ) {
            var total = 0L
            var w = first
            for (i in 0 until count) {
                total += w.unsent
                if (i + 1 < count) w = w.nextInBatch!!
            }
            if (holds) {
                heldBytes = total
                writer.gatherCopied()
                held.complete(Unit)
            } else {
                sent += total
                if (writer.advance(total)) gather(writer.stagedFirst, writer.stagedCount)
            }
        }

        fun finishHeld() = writer.gatherDone(heldBytes)

        override fun takenCancelled() = Unit
    }

    private fun plainTcp(): Pair<PackingWriter, Sink> {
        val sink = Sink()
        val writer = PackingWriter(sink) { c, r -> c.resumeWith(r) }
        sink.writer = writer
        return writer to sink
    }

    private fun bytesOf(size: Int): ReadBuffer =
        BufferFactory.managed().allocate(size.bytes).also { b ->
            repeat(size) { b.writeByte(1) }
            b.resetForRead()
        }

    /** The record layer over a socket that takes a step at once when it is given no time, and in [step] otherwise. */
    private class Socket(
        test: TestScope,
        private val step: Duration,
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
                        if (timeout.isPositive()) delay(step)
                        val n = from.byteBuffer.remaining()
                        from.byteBuffer.position(from.byteBuffer.limit())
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

    // ── a bound of nothing ───────────────────────────────────────────────────────────────────────────────────────

    @Test
    fun aBoundOfNothingSendsAllTheSocketTakesAtOnceOnPlainTcp() =
        runTest {
            for (size in listOf(10, 3 * RECORD)) {
                val (writer, sink) = plainTcp()
                assertEquals(Written.whole(size), writer.writeWithin(bytesOf(size), Duration.ZERO, handClock()))
                assertEquals(size.toLong(), sink.sent)
            }
        }

    @Test
    fun aBoundOfNothingSendsAllTheSocketTakesAtOnceOverTlsWithOneRecordAndWithSeveral() =
        runTest {
            for (size in listOf(10, 3 * RECORD)) {
                val socket = Socket(this, step = 5.milliseconds)
                assertEquals(size, socket.records.wrap(plain(size), Duration.ZERO).count)
                assertEquals(0, socket.cuts, "the connection goes on")
                assertEquals(setOf(Duration.ZERO), socket.waits.toSet(), "every record's step asked for no time")
            }
        }

    // ── a bound that passes during the write ─────────────────────────────────────────────────────────────────────

    @Test
    fun aBoundThatPassedAfterTheFirstStepStillSendsWhatTheSocketTakesAtOnceOnPlainTcp() =
        runTest {
            for (size in listOf(10, 3 * RECORD)) {
                val (writer, sink) = plainTcp()
                assertEquals(Written.whole(size), writer.writeWithin(bytesOf(size), 1.milliseconds, handClock()))
                assertEquals(size.toLong(), sink.sent)
            }
        }

    @Test
    fun aBoundThatPassedAfterTheFirstStepStillSendsWhatTheSocketTakesAtOnceOverTls() =
        runTest {
            for (size in listOf(10, 3 * RECORD)) {
                val socket = Socket(this, step = 5.milliseconds)
                assertEquals(size, socket.records.wrap(plain(size), 1.milliseconds).count)
                assertEquals(0, socket.cuts)
                // The first step had the 1 ms, which it used up five times over: the rest asked for none.
                assertEquals(listOf(1.milliseconds) + List(socket.waits.size - 1) { Duration.ZERO }, socket.waits)
            }
        }

    // ── a bound that passed while waiting for the turn ───────────────────────────────────────────────────────────

    @Test
    fun aBoundThatPassedWhileWaitingForItsTurnSendsNothingOnPlainTcp() =
        runTest {
            for (size in listOf(10, 3 * RECORD)) {
                val (writer, sink) = plainTcp()
                sink.holds = true
                val ahead = async(start = CoroutineStart.UNDISPATCHED) { writer.writeWithin(bytesOf(2), Duration.INFINITE, handClock()) }
                sink.held.await()
                val behind = async { writer.writeWithin(bytesOf(size), 50.milliseconds, handClock()) }
                runCurrent()
                delay(60.milliseconds)
                assertEquals(Written.Nothing, behind.await())
                sink.holds = false
                sink.finishHeld()
                assertEquals(Written.whole(2), ahead.await())
                assertEquals(0L, sink.sent, "nothing of the late write was given to the link")
            }
        }

    @Test
    fun aBoundThatPassedWhileWaitingForItsTurnSendsNothingOverTlsAndTheConnectionGoesOn() =
        runTest {
            for (size in listOf(10, 3 * RECORD)) {
                val socket = Socket(this, step = 4.seconds)
                val ahead = async { socket.records.wrap(plain(10), Duration.INFINITE) }
                runCurrent()
                val failure = assertFailsWith<TransportException> { socket.records.wrap(plain(size), 1.seconds) }.failure
                assertEquals(1.seconds, (failure as TransportFailure.Timeout.Write).deadline)
                assertEquals(10, ahead.await().count)
                assertEquals(1, socket.waits.size, "only the write ahead asked the socket")
                assertEquals(0, socket.cuts, "nothing of it went, so the connection goes on")
                assertEquals(10, socket.records.wrap(plain(10), 10.seconds).count)
            }
        }

    // ── a message of several pieces waits for its turn as a write does ──────────────────────────────────────────────

    /** The wait for the write ahead is a part of the bound of a message of pieces too, and nothing of it is sealed before its turn. */
    @Test
    fun aMessageOfPiecesWaitsForTheWriteAheadAndHasWhatIsLeftOfItsBound() =
        runTest {
            val socket = Socket(this, step = 4.seconds)
            val ahead = async { socket.records.wrap(plain(10), Duration.INFINITE) }
            runCurrent()
            assertEquals(1, socket.waits.size, "the write ahead is at the socket")
            val message = async { socket.records.wrapAll(10.seconds) { seal -> seal(plain(10)) } }
            runCurrent()
            assertEquals(1, socket.waits.size, "the message did not send before its turn")
            assertEquals(10, ahead.await().count)
            message.await()
            assertEquals(listOf(Duration.INFINITE, 6.seconds), socket.waits)
            assertEquals(0, socket.cuts)
        }

    @Test
    fun aMessageOfPiecesWhoseBoundPassedWhileItWaitedForItsTurnSendsNothingAndTheConnectionGoesOn() =
        runTest {
            val socket = Socket(this, step = 4.seconds)
            val ahead = async { socket.records.wrap(plain(10), Duration.INFINITE) }
            runCurrent()
            val failure = assertFailsWith<TransportException> { socket.records.wrapAll(1.seconds) { seal -> seal(plain(10)) } }.failure
            assertEquals(1.seconds, (failure as TransportFailure.Timeout.Write).deadline)
            assertEquals(10, ahead.await().count)
            assertEquals(1, socket.waits.size, "only the write ahead asked the socket")
            assertEquals(0, socket.cuts)
            assertEquals(10, socket.records.wrap(plain(10), 10.seconds).count)
        }

    private companion object {
        const val RECORD = 16 * 1024
    }
}
