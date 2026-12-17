@file:OptIn(InternalSocketApi::class, ExperimentalSansIoApi::class)

package com.ditchoom.tcp

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.MiB
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.io.Deadline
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
import com.ditchoom.transport.ClientSocket
import com.ditchoom.transport.Ended
import com.ditchoom.transport.Goodbye
import com.ditchoom.transport.GoodbyeOutcome
import com.ditchoom.transport.InternalSocketApi
import com.ditchoom.transport.SocketException
import com.ditchoom.transport.Tcp
import com.ditchoom.transport.TlsConfig
import com.ditchoom.transport.TransportConfig
import com.ditchoom.transport.bytesOf
import com.ditchoom.transport.consume
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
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
        val client: ClientSocket,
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
                .withTls(TlsConfig.Insecure)
                .observe(Tcp.Debug, recorder)
                .observe(Tcp.Info, Observer { told.trySend(it) })
        RawTlsPeer().use { peer ->
            val handshaking = async(Dispatchers.IO) { peer.accept().also { peer.handshake() } }
            val client =
                ClientSocket
                    .connect("127.0.0.1", peer.port, observing)
                    .fold({ it }, { why -> error("no connection: $why") })
            withTimeout(HANG_GUARD) { handshaking.await() }
            try {
                block(Session(client, peer, recorder, told))
            } finally {
                client.close()
            }
        }
    }

    private fun goodbyes(facts: List<Observed>) = facts.filterIsInstance<Goodbye>()

    /** The bytes written, then close_notify, then the FIN: the order on the wire, and the order the observer is told. */
    @Test
    fun aNormalCloseSendsWhatWasWrittenThenCloseNotifyThenTheFin() =
        withSession { s ->
            s.client.write(bytesOf("hello, goodbye")).fold({ }, { error("not sent: $it") })
            s.client.close()
            assertEquals(listOf(Seen.Data(14), Seen.CloseNotify, Seen.Fin), s.peerSees())
            val facts = s.facts()
            val said = goodbyes(facts).single()
            assertEquals(GoodbyeOutcome.Sent, said.outcome)
            assertEquals(14L, said.bytesOut.inWholeBytes)
            val ended = facts.filterIsInstance<Ended>().single()
            assertEquals(14L, ended.totals.bytesOut.inWholeBytes)
            assertTrue(facts.indexOf(said) < facts.indexOf(ended), "the goodbye is told before the end it belongs to: $facts")
        }

    @Test
    fun closingTwiceSaysGoodbyeOnce() =
        withSession { s ->
            s.client.close()
            s.client.close()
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
            s.client.close()
            val seen = s.peerSees()
            assertTrue(Seen.CloseNotify !in seen && seen.last() != Seen.Fin, "a failed record ended as a normal end: $seen")
            assertEquals(listOf(GoodbyeOutcome.Cut), goodbyes(s.facts()).map { it.outcome })
        }

    @Test
    fun aWriteCancelledHalfWaySendsNoCloseNotify() =
        withSession { s ->
            val writing = async(Dispatchers.Default) { s.client.writeAll(big()) }
            // The peer reads nothing more: the write is under way once its first bytes arrived, and cannot finish.
            withContext(Dispatchers.IO) { s.peer.awaitBytes() }
            writing.cancelAndJoin()
            s.client.close()
            val seen = s.peerSees()
            assertTrue(Seen.CloseNotify !in seen && seen.last() != Seen.Fin, "a cut write ended as a normal end: $seen")
            assertEquals(listOf(GoodbyeOutcome.Cut), goodbyes(s.facts()).map { it.outcome })
        }

    @Test
    fun aCloseWhileAWriteIsUnderWayReturnsAtOnceAndGivesUpAtItsLimit() =
        withSession(TransportConfig.Default.withWritePolicy(Deadline.Within(LIMIT))) { s ->
            // The write's failure is its own to report: left to fail the async, it would cancel the test's scope.
            val writing = async(Dispatchers.Default) { runCatching { s.client.writeAll(big()) }.exceptionOrNull() }
            withContext(Dispatchers.IO) { s.peer.awaitBytes() }
            s.client.close()
            assertEquals(listOf(GoodbyeOutcome.LimitReached), goodbyes(s.facts()).map { it.outcome })
            assertIs<SocketException>(withTimeout(HANG_GUARD) { writing.await() })
            assertTrue(!s.client.isOpen)
        }

    @Test
    fun aPeerThatIsGoneIsTypedAndNothingHangs() =
        withSession { s ->
            s.peer.reset()
            val why = s.client.read(Deadline.Within(HANG_GUARD)) { consume() }.fold({ error("read $it after a reset") }, { it })
            assertIs<Failure>(why)
            s.client.close()
            assertEquals(listOf(GoodbyeOutcome.PeerGone), goodbyes(s.facts()).map { it.outcome })
        }

    @Test
    fun aCloseDuringTheHandshakeEndsTheConnectWithNoGoodbye() =
        runTestNoTimeSkipping(timeout = 120.seconds) {
            RawTlsPeer().use { peer ->
                val accepting = async(Dispatchers.IO) { peer.accept() }
                val client = ClientSocket.allocate(TransportConfig.Default.withConnectTimeout(HANG_GUARD).withTls(TlsConfig.Insecure))
                val opening = async(Dispatchers.Default) { runCatching { client.open(peer.port, "127.0.0.1") } }
                withTimeout(HANG_GUARD) { accepting.await() }
                // The peer holds the ClientHello and answers nothing: the client is in its handshake.
                withContext(Dispatchers.IO) { peer.awaitBytes() }
                client.close()
                val failure = withTimeout(HANG_GUARD) { opening.await() }.exceptionOrNull()
                assertIs<SocketException>(failure)
                assertTrue(!client.isOpen)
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
    }
}
