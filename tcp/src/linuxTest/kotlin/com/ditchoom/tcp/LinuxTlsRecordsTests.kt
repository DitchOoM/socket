@file:OptIn(ExperimentalSansIoApi::class, InternalSocketApi::class, ExperimentalForeignApi::class)

package com.ditchoom.tcp

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.ByteCount
import com.ditchoom.buffer.ByteOrder
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.deterministic
import com.ditchoom.buffer.managed
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.tcp.linux.SSL_KEY_UPDATE_REQUESTED
import com.ditchoom.tcp.linux.SSL_get_write_sequence
import com.ditchoom.tcp.linux.SSL_key_update
import com.ditchoom.transport.ClosedFault
import com.ditchoom.transport.GoodbyeOutcome
import com.ditchoom.transport.InternalSocketApi
import com.ditchoom.transport.TlsFault
import com.ditchoom.transport.TransportException
import com.ditchoom.transport.TransportFailure
import com.ditchoom.transport.tls.Tls
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.yield
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/**
 * The rules of TLS over the seat, with a client and a server that meet in memory: no socket and no clock but the test's. At the end of every
 * test the library's state of both ends and every buffer were given back.
 */
class LinuxTlsRecordsTests {
    private fun paired(
        cutAt: Int = Int.MAX_VALUE,
        client: TlsConfig = TlsConfig.Insecure,
        test: suspend TestScope.(TlsPair) -> Unit,
    ) = runTest {
        val counted = CountedMemory()
        val pair = TlsPair(cutAt, counted, clientTls = client)
        try {
            test(pair)
        } finally {
            pair.release()
        }
        assertFalse(pair.sharedIsHeldByTheServersConnection(), "the server's TLS was not freed")
        assertTrue(counted.taken > 0, "no buffer came from the injected factory")
        assertEquals(0, counted.out, "buffers not given back")
    }

    private fun message(
        size: Int,
        factory: BufferFactory = BufferFactory.deterministic(),
    ): ReadBuffer =
        factory.allocate(size.bytes).also { buffer ->
            repeat(size) { buffer.writeByte(byteAt(it)) }
            buffer.resetForRead()
        }

    private fun byteAt(index: Int): Byte = (index * 31 + index / 251).toByte()

    private fun expected(size: Int) = ByteArray(size, ::byteAt)

    private fun assertClosed(
        failure: TransportFailure,
        expected: TransportFailure,
    ) = assertEquals(expected, failure)

    private suspend fun failureOf(block: suspend () -> Unit): TransportFailure = assertFailsWith<TransportException> { block() }.failure

    @Test
    fun recordsCutAtEveryByteArriveWhole() =
        paired(cutAt = 1) { pair ->
            pair.shakeHands()
            assertIs<Tls.Negotiated>(pair.client.settled)
            assertIs<Tls.Negotiated>(pair.server.settled)
            assertEquals(3_000, pair.client.write(message(3_000), Duration.INFINITE))
            assertEquals(700, pair.server.write(message(700), Duration.INFINITE))
            with(pair) {
                assertContentEquals(expected(3_000), server.take(3_000))
                assertContentEquals(expected(700), client.take(700))
            }
        }

    @Test
    fun aLongMessageIsTheSameBytesWhateverMemoryItLiesIn() =
        paired { pair ->
            pair.shakeHands()
            for (factory in listOf(BufferFactory.deterministic(), BufferFactory.managed())) {
                val long = message(300_001, factory)
                assertEquals(300_001, pair.client.write(long, Duration.INFINITE))
                assertEquals(0, long.remaining(), "the message is consumed")
                with(pair) { assertContentEquals(expected(300_001), server.take(300_001)) }
            }
        }

    @Test
    fun aGroupIsOneMessageInOrder() =
        paired { pair ->
            pair.shakeHands()
            val parts = listOf(message(10), message(0), message(40_000), message(1))
            assertEquals(40_011, pair.client.writeAll(parts, Duration.INFINITE))
            with(pair) { assertContentEquals(expected(10) + expected(40_000) + expected(1), server.take(40_011)) }
        }

    @Test
    fun theGoodbyeEndsThePeersReadsOnceAndAnEndWithoutItIsNotConfirmed() =
        paired { pair ->
            pair.shakeHands()
            pair.client.write(message(5), Duration.INFINITE)
            assertEquals(GoodbyeOutcome.Sent, pair.client.goodbye(5.seconds))
            assertEquals(GoodbyeOutcome.AlreadySent, pair.client.goodbye(5.seconds))
            with(pair) { assertContentEquals(expected(5), server.take(5)) }
            repeat(2) { assertClosed(failureOf { pair.server.read(Duration.INFINITE) }, TransportFailure.Closed.EndOfStream) }
            // The other direction still goes, and its end comes without a goodbye.
            pair.server.write(message(9), Duration.INFINITE)
            with(pair) { assertContentEquals(expected(9), client.take(9)) }
            pair.clientWire.arriving.close()
            assertClosed(failureOf { pair.client.read(Duration.INFINITE) }, TransportFailure.Closed.EndUnconfirmed)
        }

    @Test
    fun aReadHasOneWaitHoweverManyPiecesARecordComesIn() =
        paired(cutAt = 7) { pair ->
            pair.shakeHands()
            val waits = ArrayList<Duration>()
            pair.serverWire.beforeReceive = {
                waits += it
                pair.clock.advance(1.seconds)
            }
            pair.client.write(message(20), Duration.INFINITE)
            with(pair) { assertContentEquals(expected(20), server.take(20, 30.seconds)) }
            assertTrue(waits.size > 3, "the record came in ${waits.size} pieces")
            assertEquals(List(waits.size) { 30.seconds - it.seconds }, waits)
        }

    @Test
    fun aReadWhoseWaitIsOverGoesToTheSocketAFewTimesMoreAndNamesTheWaitItWasAskedFor() =
        paired(cutAt = 1) { pair ->
            pair.shakeHands()
            var asked = 0
            pair.serverWire.beforeReceive = {
                asked++
                pair.clock.advance(10.seconds)
            }
            pair.client.write(message(20), Duration.INFINITE)
            val late = assertIs<TransportFailure.Timeout.Read>(failureOf { pair.server.read(10.seconds) })
            assertEquals(10.seconds, late.deadline)
            assertEquals(1 + 16, asked)
            // Nothing of the record was lost with the read.
            pair.serverWire.beforeReceive = { }
            with(pair) { assertContentEquals(expected(20), server.take(20)) }
        }

    @Test
    fun aWriteIsBoundedWithItsWaitForTheMessageAhead() =
        paired { pair ->
            pair.shakeHands()
            val ahead = CompletableDeferred<Unit>()
            pair.clientWire.beforeSend = {
                ahead.await()
                true
            }
            val first = launch(start = CoroutineStart.UNDISPATCHED) { pair.client.write(message(10), Duration.INFINITE) }
            val second = async(start = CoroutineStart.UNDISPATCHED) { failureOf { pair.client.write(message(11), 5.seconds) } }
            pair.clock.advance(5.seconds)
            assertEquals(5.seconds, assertIs<TransportFailure.Timeout.Write>(second.await()).deadline)
            ahead.complete(Unit)
            first.join()
            // The message that never had its turn took nothing with it.
            assertEquals(0, pair.clientWire.cuts)
            pair.client.write(message(12), Duration.INFINITE)
            with(pair) { assertContentEquals(expected(10) + expected(12), server.take(22)) }
        }

    @Test
    fun aMessageCutInTheMiddleIsFollowedByNothing() =
        paired { pair ->
            pair.shakeHands()
            var sends = 0
            pair.clientWire.beforeSend = {
                pair.clock.advance(3.seconds)
                ++sends < 3
            }
            pair.clientWire.sendsWithin.clear()
            val message = message(400_000)
            assertIs<TransportFailure.Timeout.Write>(failureOf { pair.client.write(message, 20.seconds) })
            assertEquals(listOf(20.seconds, 17.seconds, 14.seconds), pair.clientWire.sendsWithin)
            assertEquals(1, pair.clientWire.cuts)
            assertEquals(400_000, message.remaining(), "a message that did not go whole keeps its position")
            pair.clientWire.beforeSend = { error("something followed a cut message") }
            assertIs<TlsFault.IoFailed>(failureOf { pair.client.write(message(1), Duration.INFINITE) })
            assertIs<TlsFault.IoFailed>(failureOf { pair.client.endWrites(5.seconds) { } })
            assertEquals(GoodbyeOutcome.Cut, pair.client.goodbye(5.seconds))
        }

    @Test
    fun aWriteCancelledWithAPartOutCutsTheConnection() =
        paired { pair ->
            pair.shakeHands()
            val never = CompletableDeferred<Boolean>()
            pair.clientWire.beforeSend = { never.await() }
            val writing = launch(start = CoroutineStart.UNDISPATCHED) { pair.client.write(message(10), Duration.INFINITE) }
            writing.cancelAndJoin()
            assertEquals(1, pair.clientWire.cuts)
        }

    @Test
    fun aRecordThatFailsItsCheckIsToldToThePeerAndEndsBothDirections() =
        paired { pair ->
            pair.shakeHands()
            pair.client.write(message(6), Duration.INFINITE)
            pair.clientWire.changed = { it.also { bytes -> bytes[bytes.size - 1] = (bytes[bytes.size - 1] + 1).toByte() } }
            pair.client.write(message(7), Duration.INFINITE)
            // What came before it is not lost.
            with(pair) { assertContentEquals(expected(6), server.take(6)) }
            val refused = failureOf { pair.server.read(Duration.INFINITE) }
            assertIs<TlsFault>(refused)
            assertEquals(refused, failureOf { pair.server.read(Duration.INFINITE) })
            assertEquals(refused, failureOf { pair.server.write(message(1), Duration.INFINITE) })
            // bad_record_mac, not an end; and told by the read that refused the record, before anybody closes.
            val told = assertIs<TlsFault>(failureOf { pair.client.read(Duration.INFINITE) })
            assertTrue("bad_record_mac" in told.description.lowercase() || "(20)" in told.description, told.description)
            assertEquals(GoodbyeOutcome.Cut, pair.server.goodbye(5.seconds))
        }

    @Test
    fun aRefusalInTheHandshakeIsToldToThePeer() =
        paired(client = TlsConfig.Default) { pair ->
            val server = async { failureOf { pair.server.handshake() } }
            assertIs<TransportFailure.Tls>(failureOf { pair.client.handshake() })
            assertIs<TlsFault.RefusedByPeer>(server.await())
            assertEquals(Tls.None, pair.client.settled)
        }

    @Test
    fun aHandshakeCancelledWhileItWaitsFreesEverything() =
        paired { pair ->
            val shaking = launch(start = CoroutineStart.UNDISPATCHED) { pair.client.handshake() }
            // The close of a connection in its handshake waits for no turn.
            assertEquals(GoodbyeOutcome.PeerGone, pair.client.goodbye(5.seconds))
            shaking.cancelAndJoin()
        }

    @Test
    fun aReadCancelledInTheMiddleOfARecordLosesNothing() =
        paired(cutAt = 9) { pair ->
            pair.shakeHands()
            pair.client.write(message(8), Duration.INFINITE)
            val last = pair.serverWire.arriving
            val pieces = generateSequence { last.tryReceive().getOrNull() }.toList()
            last.send(pieces.first())
            val reading = launch(start = CoroutineStart.UNDISPATCHED) { pair.server.read(Duration.INFINITE) }
            yield()
            reading.cancelAndJoin()
            pieces.drop(1).forEach { last.send(it) }
            with(pair) { assertContentEquals(expected(8), server.take(8)) }
        }

    @Test
    fun aReleasedConnectionReadsAndWritesNothing() =
        paired { pair ->
            pair.shakeHands()
            pair.client.write(message(8), Duration.INFINITE)
            repeat(2) { pair.server.release() }
            assertIs<ClosedFault>(failureOf { pair.server.read(Duration.INFINITE) })
            assertIs<ClosedFault>(failureOf { pair.server.write(message(1), Duration.INFINITE) })
        }

    /** A release during a read's step, with a write queued for the next one. */
    @Test
    fun aReleaseBesideACancelledWriterThatIsHandedTheStepFreesEverything() = aReleaseInAStepFrees { it.cancelAndJoin() }

    @Test
    fun aReleaseBesideAWriterThatWaitsForTheStepFreesEverything() = aReleaseInAStepFrees { it.join() }

    private fun aReleaseInAStepFrees(ends: suspend (writer: Job) -> Unit) =
        runTest {
            val factory = HookedMemory()
            val pair = TlsPair(factory = factory)
            pair.shakeHands()
            // One message read whole, so that the read under test begins at the wire.
            pair.client.write(message(4), Duration.INFINITE)
            with(pair) { server.take(4) }
            pair.client.write(message(5), Duration.INFINITE)
            lateinit var writer: Job
            factory.beforeEach = {
                if (pair.server.standing() == "in a step") {
                    // The writer makes a buffer too, on its way to the step it waits for.
                    factory.beforeEach = { }
                    writer =
                        launch(start = CoroutineStart.UNDISPATCHED) {
                            try {
                                pair.server.write(message(3), Duration.INFINITE)
                                error("a released connection took a message")
                            } catch (refused: TransportException) {
                                assertIs<ClosedFault>(refused.failure)
                            }
                        }
                    pair.server.release()
                }
            }
            // The pool is empty, so the room for the plaintext is made inside the read's step.
            val taken = List(64) { pair.memory.takeRaw((64 * 1024).bytes) }
            assertEquals(5, pair.server.read(Duration.INFINITE).remaining())
            ends(writer)
            assertFalse(pair.sharedIsHeldByTheServersConnection(), "released, and nobody in a step: the server's TLS was not freed")
            taken.forEach(pair.memory::giveBackRaw)
            pair.release()
        }

    @Test
    fun aWriteThatDidNotGoWholeKeepsThePositionOfEveryBuffer() =
        paired { pair ->
            pair.shakeHands()
            pair.clientWire.beforeSend = { false }
            val short = message(10)
            assertIs<TransportFailure.Timeout.Write>(failureOf { pair.client.write(short, 5.seconds) })
            assertEquals(10, short.remaining())
        }

    @Test
    fun aGroupThatDidNotGoWholeKeepsThePositionOfEveryBuffer() =
        paired { pair ->
            pair.shakeHands()
            pair.clientWire.beforeSend = { false }
            val parts = listOf(message(10), message(20))
            assertIs<TransportFailure.Timeout.Write>(failureOf { pair.client.writeAll(parts, 5.seconds) })
            assertEquals(listOf(10, 20), parts.map { it.remaining() })
        }

    /** A socket that dies under our own flight ends the handshake, as one that dies while we wait for the peer's. */
    @Test
    fun aFlightThatCannotBeSentIsAFailedHandshake() =
        paired { pair ->
            pair.clientWire.beforeSend = { throw TransportException(TransportFailure.Closed.ConnectionReset()) }
            val thrown = assertFailsWith<TransportException> { pair.client.handshake() }
            assertIs<TlsFault.HandshakeFailed>(thrown.failure)
            assertIs<TransportFailure.Closed.ConnectionReset>((thrown.cause as TransportException).failure)
        }

    @Test
    fun aPairThatIsQuietHoldsNoBuffer() =
        runTest {
            val counted = CountedMemory()
            val pair = TlsPair(factory = counted)
            pair.shakeHands()
            pair.client.write(message(5), Duration.INFINITE)
            with(pair) { server.take(5) }
            val waiting = launch(start = CoroutineStart.UNDISPATCHED) { pair.server.read(Duration.INFINITE) }
            assertTrue(counted.out > 0, "a pair at work keeps its rooms")
            println("[idle tls pair] ${counted.out} buffers kept as it goes quiet")
            repeat(2) { pair.clock.advance(WhenQuiet.QUIET) }
            assertEquals(0, counted.out, "a quiet pair holds buffers")
            // The next message finds a connection that works as before.
            waiting.cancelAndJoin()
            pair.client.write(message(9), Duration.INFINITE)
            with(pair) { assertContentEquals(expected(9), server.take(9)) }
            pair.release()
        }

    @Test
    fun aPeersKeyUpdateIsAnsweredWithNewKeysOfOurs() =
        paired { pair ->
            pair.shakeHands()
            repeat(5) { pair.server.write(message(6), Duration.INFINITE) }
            with(pair) { client.take(30) }
            val before = SSL_get_write_sequence(pair.serverEnd.ssl)
            assertTrue(before >= 5u, "records sealed with one key: $before")
            repeat(3) { round ->
                assertEquals(1, SSL_key_update(pair.clientEnd.ssl, SSL_KEY_UPDATE_REQUESTED))
                pair.client.write(message(700 + round), Duration.INFINITE)
                with(pair) { assertContentEquals(expected(700 + round), server.take(700 + round)) }
                pair.server.write(message(80 + round), Duration.INFINITE)
                assertEquals(1uL, SSL_get_write_sequence(pair.serverEnd.ssl), "one record since our keys changed, in round $round")
                with(pair) { assertContentEquals(expected(80 + round), client.take(80 + round)) }
            }
        }
}

/** Memory that runs [beforeEach] before it makes a buffer. */
private class HookedMemory(
    private val inner: BufferFactory = BufferFactory.deterministic(),
) : BufferFactory by inner {
    var beforeEach: () -> Unit = {}

    override fun allocate(
        size: ByteCount,
        byteOrder: ByteOrder,
    ): PlatformBuffer {
        beforeEach()
        return inner.allocate(size, byteOrder)
    }
}
