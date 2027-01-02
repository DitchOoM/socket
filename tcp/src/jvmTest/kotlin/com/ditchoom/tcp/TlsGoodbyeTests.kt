@file:OptIn(InternalSocketApi::class, ExperimentalSansIoApi::class, InternalIoApi::class)

package com.ditchoom.tcp

import com.ditchoom.address.Dial
import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.MiB
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.WriteBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.codec.Codec
import com.ditchoom.buffer.codec.DecodeContext
import com.ditchoom.buffer.codec.EncodeContext
import com.ditchoom.buffer.codec.WireSize
import com.ditchoom.io.Clocks
import com.ditchoom.io.Deadline
import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.chunk.SendBudget
import com.ditchoom.io.loop.ChannelLoop
import com.ditchoom.io.loop.LoopStopped
import com.ditchoom.io.loop.LoopTask
import com.ditchoom.io.queue
import com.ditchoom.io.read
import com.ditchoom.io.write
import com.ditchoom.outcome.Failure
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.Latest
import com.ditchoom.sansio.Observed
import com.ditchoom.sansio.Observer
import com.ditchoom.sansio.Recorder
import com.ditchoom.sansio.WhenFull
import com.ditchoom.tcp.RawTlsPeer.Seen
import com.ditchoom.tcp.internal.seat.GOODBYE_LIMIT
import com.ditchoom.tcp.internal.seat.SeatTcpConnection
import com.ditchoom.transport.Buffers
import com.ditchoom.transport.BuffersEnded
import com.ditchoom.transport.Ended
import com.ditchoom.transport.Goodbye
import com.ditchoom.transport.GoodbyeOutcome
import com.ditchoom.transport.InternalSocketApi
import com.ditchoom.transport.SocketCloseAsked
import com.ditchoom.transport.TransportConfig
import com.ditchoom.transport.TransportException
import com.ditchoom.transport.bytesOf
import com.ditchoom.transport.consume
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import java.util.concurrent.CountDownLatch
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * What the peer of a TLS client really receives when the client closes, against a peer that reads the wire itself
 * ([RawTlsPeer]), and what the client's observer is told ([Goodbye], then [Ended]) about it.
 */
class TlsGoodbyeTests {
    private class Session(
        val client: TcpConnection,
        val peer: RawTlsPeer,
        private val recorder: Recorder<Latest>,
        private val told: Channel<Observed>,
    ) {
        /** The facts recorded once the connection's [Ended] was told, in order. */
        suspend fun facts(): List<Observed> {
            withTimeout(HANG_GUARD) {
                while (true) if (told.receive() is Ended) break
            }
            return recorder.recording().all.map { it.fact }
        }

        suspend fun peerSees(): List<Seen> = withContext(Dispatchers.IO) { withTimeout(HANG_GUARD) { peer.readAll() } }
    }

    private fun withSession(
        config: TransportConfig = TransportConfig.Default,
        block: suspend CoroutineScope.(Session) -> Unit,
    ) = runTestNoTimeSkipping(timeout = 120.seconds) {
        val recorder = Recorder(1.MiB, WhenFull.DropOldest)
        val told = Channel<Observed>(Channel.UNLIMITED)
        val observing =
            config
                .withConnectTimeout(10.seconds)
                .observe(Tcp.Debug, recorder)
                .observe(Tcp.Info, Observer { told.trySend(it) })
        RawTlsPeer().use { peer ->
            val handshaking = async(Dispatchers.IO) { peer.accept().also { peer.handshake() } }
            val client =
                TcpConnection
                    .connect(Dial("127.0.0.1", peer.port), TlsConfig.Insecure, config = observing)
                    .fold({ it }, { why -> error("no connection: $why") })
            withTimeout(HANG_GUARD) { handshaking.await() }
            try {
                block(Session(client, peer, recorder, told))
            } finally {
                client.closeInBackground()
            }
        }
    }

    private fun goodbyes(facts: List<Observed>) = facts.filterIsInstance<Goodbye>()

    /** The bytes written, then close_notify, then the FIN: the order on the wire, and the order the observer is told. */
    @Test
    fun aNormalCloseSendsWhatWasWrittenThenCloseNotifyThenTheFin() =
        withSession { s ->
            s.client.write(bytesOf("hello, goodbye")).fold({ }, { error("not sent: $it") })
            s.client.closeInBackground()
            assertEquals(listOf(Seen.Data(14), Seen.CloseNotify, Seen.Fin), s.peerSees())
            val facts = s.facts()
            val said = goodbyes(facts).single()
            assertEquals(GoodbyeOutcome.Sent, said.outcome)
            assertEquals(14L, said.bytesOut.inWholeBytes)
            val ended = facts.filterIsInstance<Ended>().single()
            assertEquals(14L, ended.totals.bytesOut.inWholeBytes)
            assertTrue(facts.indexOf(said) < facts.indexOf(ended), "the goodbye is told before the end it belongs to: $facts")
        }

    /** A clean TLS end tells, in this order: the close asked, the goodbye, the end, then the memory, none of it still out. */
    @Test
    fun aCleanEndTellsTheAskTheGoodbyeTheEndThenTheMemoryWithNothingStillOut() {
        val told = Channel<Observed>(Channel.UNLIMITED)
        val config = TransportConfig.Default.observe(Tcp.Info + Buffers.Info, Observer { told.trySend(it) })
        withSession(config) { s ->
            s.client.write(bytesOf("hello, goodbye")).fold({ }, { error("not sent: $it") })
            s.client.closeInBackground()
            assertEquals(listOf(Seen.Data(14), Seen.CloseNotify, Seen.Fin), s.peerSees())
            val seen = ArrayList<Observed>()
            withTimeout(HANG_GUARD) { while (seen.none { it is BuffersEnded }) seen += told.receive() }
            val order =
                seen.mapNotNull {
                    when (it) {
                        is SocketCloseAsked -> "asked"
                        is Goodbye -> "goodbye"
                        is Ended -> "ended"
                        is BuffersEnded -> "buffers"
                        else -> null
                    }
                }
            assertEquals(listOf("asked", "goodbye", "ended", "buffers"), order, "$seen")
            val buffers = seen.filterIsInstance<BuffersEnded>().single()
            assertTrue(buffers.stillOut.isEmpty, "a clean connection holds nothing when its end is told: $buffers")
        }
    }

    @Test
    fun closingTwiceSaysGoodbyeOnce() =
        withSession { s ->
            s.client.closeInBackground()
            s.client.closeInBackground()
            assertEquals(listOf(Seen.CloseNotify, Seen.Fin), s.peerSees())
            assertEquals(listOf(GoodbyeOutcome.Sent), goodbyes(s.facts()).map { it.outcome })
        }

    @Test
    fun anAbortSendsNoCloseNotify() =
        withSession { s ->
            s.client.write(bytesOf("cut")).fold({ }, { error("not sent: $it") })
            s.client.abort()
            val seen = s.peerSees()
            assertTrue(Seen.CloseNotify !in seen && seen.last() != Seen.Fin, "a cut looked like a normal end: $seen")
            assertEquals(listOf(GoodbyeOutcome.Aborted), goodbyes(s.facts()).map { it.outcome })
        }

    @Test
    fun aRecordThatFailedSendsNoCloseNotify() =
        withSession { s ->
            val reading = async(Dispatchers.Default) { s.client.read(Deadline.Within(HANG_GUARD)) { consume() } }
            s.peer.sendGarbageRecord()
            assertIs<Failure>(withTimeout(HANG_GUARD) { reading.await() }.fold({ error("a bad record was read: $it") }, { it }))
            s.client.closeInBackground()
            val seen = s.peerSees()
            // The peer hears why (RFC 8446 section 6.2), and no goodbye.
            assertEquals<List<Seen>>(listOf(Seen.FatalAlert("bad_record_mac")), seen)
            assertEquals(listOf(GoodbyeOutcome.Cut), goodbyes(s.facts()).map { it.outcome })
        }

    @Test
    fun aWriteCancelledHalfWaySendsNoCloseNotify() =
        withSession { s ->
            val writing = async(Dispatchers.Default) { s.client.writeAll(big()) }
            // The peer reads nothing more: the write is under way once its first bytes arrived, and cannot finish.
            withContext(Dispatchers.IO) { s.peer.awaitBytes() }
            writing.cancelAndJoin()
            s.client.closeInBackground()
            assertEquals(listOf(GoodbyeOutcome.Cut), goodbyes(s.facts()).map { it.outcome })
            s.peer.asksWhileItWaits()
            val seen = s.peerSees()
            assertTrue(Seen.CloseNotify !in seen && seen.last() != Seen.Fin, "a cut write ended as a normal end: $seen")
        }

    /** The reset of a cut message waits for the loop as the close runs: neither our close_notify nor an end goes ahead of it. */
    @Test
    fun aCloseThatPassesTheResetSendsNoCloseNotify() =
        withSession { s ->
            val seat = (s.client.engine as SeatTcpConnection).linkSeat
            val held = CountDownLatch(1)
            val release = CountDownLatch(1)
            seat.loop.submit(
                object : LoopTask() {
                    override fun run(loop: ChannelLoop) {
                        held.countDown()
                        release.await()
                    }

                    override fun gone(end: LoopStopped) = held.countDown()
                },
            )
            held.await()
            seat.abort()
            s.client.closeInBackground()
            try {
                // The end is told once the close is through, its part in the background too: only then the loop goes on.
                s.facts()
            } finally {
                release.countDown()
            }
            // macOS may drop a reset sent right behind data: the peer asks once more.
            s.peer.asksWhileItWaits()
            assertEquals(listOf<Seen>(Seen.Reset), s.peerSees())
        }

    /** TLS cannot take a cut record back, so nothing can follow it: the peer hears that at once, and not when the app closes. */
    @Test
    fun aWriteCancelledHalfWayEndsTheConnectionWithoutAClose() =
        withSession { s ->
            val writing = async(Dispatchers.Default) { s.client.writeAll(big()) }
            withContext(Dispatchers.IO) { s.peer.awaitBytes() }
            writing.cancelAndJoin()
            // The end is told with no close of ours: this waits for it.
            assertEquals(listOf(GoodbyeOutcome.Cut), goodbyes(s.facts()).map { it.outcome })
            assertTrue(s.client.life() != TcpConnectionLife.Open)
        }

    @Test
    fun aCloseWhileAWriteIsUnderWayReturnsAtOnceAndGivesUpAtItsLimit() =
        withSession(TransportConfig.Default.withWritePolicy(Deadline.Within(LIMIT))) { s ->
            // The write's failure is its own to report: left to fail the async, it would cancel the test's scope.
            val writing = async(Dispatchers.Default) { runCatching { s.client.writeAll(big()) }.exceptionOrNull() }
            withContext(Dispatchers.IO) { s.peer.awaitBytes() }
            s.client.closeInBackground()
            assertEquals(listOf(GoodbyeOutcome.LimitReached), goodbyes(s.facts()).map { it.outcome })
            assertIs<TransportException>(withTimeout(HANG_GUARD) { writing.await() })
            assertTrue(s.client.life() != TcpConnectionLife.Open)
        }

    @Test
    fun aPeerThatIsGoneIsTypedAndNothingHangs() =
        withSession { s ->
            s.peer.reset()
            val why = s.client.read(Deadline.Within(HANG_GUARD)) { consume() }.fold({ error("read $it after a reset") }, { it })
            assertIs<Failure>(why)
            s.client.closeInBackground()
            assertEquals(listOf(GoodbyeOutcome.PeerGone), goodbyes(s.facts()).map { it.outcome })
        }

    @Test
    fun aCloseDuringTheHandshakeEndsTheConnectWithNoGoodbye() =
        runTestNoTimeSkipping(timeout = 120.seconds) {
            RawTlsPeer().use { peer ->
                val accepting = async(Dispatchers.IO) { peer.accept() }
                val client =
                    TcpConnection.allocate(
                        TcpConfig.client(TransportConfig.Default.withConnectTimeout(HANG_GUARD), tls = TlsConfig.Insecure),
                    )
                val opening = async(Dispatchers.Default) { runCatching { client.open(Dial("127.0.0.1", peer.port)) } }
                withTimeout(HANG_GUARD) { accepting.await() }
                // The peer holds the ClientHello and answers nothing: the client is in its handshake.
                withContext(Dispatchers.IO) { peer.awaitBytes() }
                client.close()
                val failure = withTimeout(HANG_GUARD) { opening.await() }.exceptionOrNull()
                assertIs<TransportException>(failure)
                assertTrue(!client.isOpen)
            }
        }

    /** A message of [size] bytes, written to leave in the connection's gather and so owed until the peer reads it. */
    private class Message(
        val size: Int,
    ) : Codec<Int> {
        override val wireSize: WireSize = WireSize.exact(size.bytes)

        override fun encode(
            buffer: WriteBuffer,
            value: Int,
            context: EncodeContext,
        ) {
            buffer.writeInt(value)
            repeat(size - 4) { buffer.writeByte(value.toByte()) }
        }

        override fun decode(
            buffer: ReadBuffer,
            context: DecodeContext,
        ): Int = buffer.readInt().also { buffer.position(buffer.position() + size - 4) }
    }

    private val owedBudget = SendBudget(highBytes = 64 shl 20, lowBytes = 16 shl 20)

    private suspend fun TcpConnection.owe(messages: Int) {
        val codec = Message(MESSAGE_BYTES)
        repeat(messages) { queue(it, codec).fold({ }, { why -> error("not owed: $why") }) }
    }

    /**
     * A reader slower than the goodbye's limit in total still gets every byte, and then the close_notify: the owed writes keep the
     * connection's own write policy, and the goodbye's limit (read on the connection's clock) begins when they are gone, not when
     * close was called.
     */
    @Test
    fun aReaderSlowerThanTheGoodbyeLimitGetsEveryByteThenTheCloseNotify() {
        val clock = ControlledClock()
        val clocks = Clocks(clock, Clocks.System.wall)
        withSession(TransportConfig.Default.withSendBudget(owedBudget).withClocks(clocks)) { s ->
            s.client.owe(OWED_MESSAGES)
            s.client.closeInBackground()
            // Far past the goodbye's limit while the peer reads nothing: the bytes owed are still owed, and nothing was cut.
            clock.advance(100.seconds)
            val seen = async(Dispatchers.IO) { s.peerSees() }
            assertEquals(
                listOf(Seen.Data(OWED_MESSAGES * MESSAGE_BYTES), Seen.CloseNotify, Seen.Fin),
                withTimeout(HANG_GUARD) { seen.await() },
            )
            assertEquals(listOf(GoodbyeOutcome.Sent), goodbyes(s.facts()).map { it.outcome })
            assertTrue((100.seconds + GOODBYE_LIMIT).inWholeNanoseconds in clock.slept, "the limit began after the writes: ${clock.slept}")
            assertTrue(clock.slept.none { it == GOODBYE_LIMIT.inWholeNanoseconds }, "the limit began at the close: ${clock.slept}")
        }
    }

    /** A peer that never reads cannot hold the goodbye: the write under way is cut at the goodbye's limit, and told so. */
    @Test
    fun aPeerThatNeverReadsDoesNotHoldTheGoodbyePastItsLimit() {
        val clock = ControlledClock()
        val clocks = Clocks(clock, Clocks.System.wall)
        withSession(TransportConfig.Default.withClocks(clocks)) { s ->
            val writing = async(Dispatchers.Default) { runCatching { s.client.writeAll(big()) }.exceptionOrNull() }
            withContext(Dispatchers.IO) { s.peer.awaitBytes() }
            s.client.closeInBackground()
            // The goodbye waits behind the write under way; the clock reaching its limit gives it up.
            withTimeout(HANG_GUARD) { clock.awaitSleepUntil(GOODBYE_LIMIT) }
            clock.advance(GOODBYE_LIMIT)
            assertEquals(listOf(GoodbyeOutcome.LimitReached), goodbyes(s.facts()).map { it.outcome })
            assertIs<TransportException>(withTimeout(HANG_GUARD) { writing.await() })
            assertTrue(s.client.life() != TcpConnectionLife.Open)
        }
    }

    private fun big(): ReadBuffer =
        BufferFactory.Default
            .allocate(
                64
                    .MiB.inWholeBytes
                    .toInt()
                    .bytes,
            ).also {
                it.position(it.limit())
                it.resetForRead()
            }

    private companion object {
        val HANG_GUARD = 60.seconds
        val LIMIT: Duration = 300.milliseconds
        const val MESSAGE_BYTES = 4096

        /** 32 MiB: more than the connection's buffers and the kernel's hold, so it is owed until the peer reads. */
        const val OWED_MESSAGES = 8192
    }
}
