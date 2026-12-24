@file:OptIn(com.ditchoom.sansio.ExperimentalSansIoApi::class)

package com.ditchoom.tcp

import com.ditchoom.buffer.BaseJvmBuffer
import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.unwrapFully
import com.ditchoom.buffer.writeBytes
import com.ditchoom.sansio.testkit.VirtualClock
import com.ditchoom.transport.ClosedFault
import com.ditchoom.transport.GoodbyeOutcome
import com.ditchoom.transport.TransportException
import com.ditchoom.transport.TransportFailure
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * The limit of our close_notify counts from its turn: a write that holds the connection has its own bound.
 * The clock is held by the test, so what rings the limit is the test, never the time a machine takes.
 */
class TlsCloseNotifyLimitTests {
    @Test
    fun aCloseNotifyThatHadTheConnectionAndMeetsItsLimitIsToldAsCut() {
        runBlocking {
            withTimeout(HANG_GUARD) {
                val clock = VirtualClock()
                val pair = InMemoryTlsPair(clock)
                pair.handshake()
                val release = pair.stallNextWrite()
                val closing = async { pair.client.sendCloseNotify(LIMIT) }
                pair.writeStalled.await()
                clock.advance(LIMIT.inWholeNanoseconds)
                assertEquals(CloseNotifyEnd.AlertCut, closing.await())
                release.complete(Unit)
            }
        }
    }

    @Test
    fun aCloseNotifyWithTimeLeftIsSent() {
        runBlocking {
            withTimeout(HANG_GUARD) {
                val pair = InMemoryTlsPair(VirtualClock())
                pair.handshake()
                assertEquals(CloseNotifyEnd.Sent, pair.client.sendCloseNotify(LIMIT))
                assertEquals(ServerSaw.ClosedAfter(""), pair.serverReads(untilBytes = Int.MAX_VALUE))
            }
        }
    }

    /** The write ahead ends in time: its record leaves first, close_notify once and last. */
    @Test
    fun aWriteThatHoldsTheConnectionAsTheCloseStartsLeavesFirst() =
        behindAWrite { pair, _, release, writing ->
            val closing = async { pair.client.sendCloseNotify(LIMIT) }
            untilItWaits()
            release.complete(Unit)
            writing.join()
            assertEquals(CloseNotifyEnd.Sent, closing.await())
            assertClosedOnceAfter(AHEAD, pair)
        }

    /** However slow the peer takes the write ahead: that write has its own bound, and the limit is the close_notify's alone. */
    @Test
    fun theLimitDoesNotRunBehindAWriteThatHoldsTheConnection() =
        behindAWrite { pair, clock, release, writing ->
            val closing = async { pair.client.sendCloseNotify(LIMIT) }
            untilItWaits()
            clock.advance(LIMIT.inWholeNanoseconds * 10)
            untilItWaits()
            assertTrue(closing.isActive, "it still waits for the write ahead")
            release.complete(Unit)
            writing.join()
            assertEquals(CloseNotifyEnd.Sent, closing.await())
            assertClosedOnceAfter(AHEAD, pair)
        }

    /** A bounded write waits for its turn within its bound; past it nothing of it went, and the connection goes on. */
    @Test
    fun aWriteWhoseBoundPassesInTheLineSendsNothingAndTheConnectionGoesOn() =
        behindAWrite { pair, clock, release, writing ->
            val late = async { runCatching { pair.client.wrap(plain("never"), LIMIT) } }
            untilItWaits()
            clock.advance(LIMIT.inWholeNanoseconds)
            val failure = late.await().exceptionOrNull()
            assertTrue(failure is TransportException && failure.failure is TransportFailure.Timeout.Write, "$failure")
            release.complete(Unit)
            writing.join()
            assertEquals(CloseNotifyEnd.Sent, pair.client.sendCloseNotify(LIMIT))
            assertClosedOnceAfter(AHEAD, pair)
        }

    /** After a write that was cut nothing is sealed: the peer would read the next message as the rest of this one. */
    @Test
    fun aWriteAfterACutOneIsRefused() =
        behindAWrite { pair, _, release, writing ->
            writing.cancelAndJoin()
            assertFailsWith<TransportException> { pair.client.wrap(plain("after"), Duration.INFINITE) }
            assertEquals(CloseNotifyEnd.WriteCut, pair.client.sendCloseNotify(LIMIT))
            release.complete(Unit)
        }

    /** Cancelled in the wait, the close made nothing: the record leaves whole, and the goodbye after it is the one close_notify. */
    @Test
    fun aCloseCancelledBehindAWriteLeavesTheOneCloseNotifyToTheGoodbye() =
        behindAWrite { pair, _, release, writing ->
            val closing = async { pair.client.sendCloseNotify(LIMIT) }
            untilItWaits()
            closing.cancelAndJoin()
            assertTrue(writing.isActive, "the write ahead is still held by its peer")
            release.complete(Unit)
            writing.join()
            assertEquals(GoodbyeOutcome.Sent, pair.client.sayGoodbye())
            assertClosedOnceAfter(AHEAD, pair)
        }

    /** Runs [test] with the write of [AHEAD] sealed, holding the connection, and held by its peer until `release`. */
    private fun behindAWrite(test: suspend CoroutineScope.(InMemoryTlsPair, VirtualClock, CompletableDeferred<Unit>, Job) -> Unit) {
        runBlocking {
            withTimeout(HANG_GUARD) {
                val clock = VirtualClock()
                val pair = InMemoryTlsPair(clock)
                pair.handshake()
                val release = pair.stallNextWrite()
                val writing = launch { pair.client.wrap(plain(AHEAD), Duration.INFINITE) }
                pair.writeStalled.await()
                test(pair, clock, release, writing)
            }
        }
    }

    /** On this one thread, every coroutine started runs until it waits: the close is behind the write, its limit armed. */
    private suspend fun untilItWaits() = repeat(TURNS) { yield() }

    /** The server opened [text] and then one close_notify; a second close and a write after it put nothing more on the wire. */
    private suspend fun assertClosedOnceAfter(
        text: String,
        pair: InMemoryTlsPair,
    ) {
        assertEquals(CloseNotifyEnd.AlreadySent, pair.client.sendCloseNotify(LIMIT))
        val late = assertFailsWith<TransportException> { pair.client.wrap(plain("late"), Duration.INFINITE) }
        assertEquals(ClosedFault.WriteFinished, late.failure)
        assertEquals(ServerSaw.ClosedAfter(text), pair.serverReads(untilBytes = Int.MAX_VALUE))
        assertEquals(0, pair.leftOnTheWire())
    }

    private fun plain(text: String): BaseJvmBuffer {
        val bytes = text.encodeToByteArray()
        val buffer = BufferFactory.Default.allocate(bytes.size.bytes)
        buffer.writeBytes(bytes)
        buffer.resetForRead()
        return buffer.unwrapFully() as BaseJvmBuffer
    }

    private companion object {
        const val AHEAD = "the write ahead"

        /** More turns than a started close takes to its wait. */
        const val TURNS = 10
        val LIMIT = 500.milliseconds
        val HANG_GUARD = 20.seconds
    }
}
