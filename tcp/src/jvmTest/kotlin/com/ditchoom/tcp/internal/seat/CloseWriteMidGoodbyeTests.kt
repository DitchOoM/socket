@file:OptIn(
    com.ditchoom.sansio.ExperimentalSansIoApi::class,
    com.ditchoom.io.InternalIoApi::class,
    com.ditchoom.transport.InternalSocketApi::class,
)

package com.ditchoom.tcp.internal.seat

import com.ditchoom.address.Dial
import com.ditchoom.buffer.BaseJvmBuffer
import com.ditchoom.io.Clocks
import com.ditchoom.io.Deadline
import com.ditchoom.leakkit.leaked
import com.ditchoom.tcp.ControlledClock
import com.ditchoom.tcp.RawTlsPeer
import com.ditchoom.tcp.RawTlsPeer.Seen
import com.ditchoom.tcp.TcpConfig
import com.ditchoom.tcp.TlsConfig
import com.ditchoom.transport.TransportConfig
import com.ditchoom.transport.TransportException
import com.ditchoom.transport.TransportFailure
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import java.net.InetSocketAddress
import java.nio.channels.SocketChannel
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/**
 * A `closeWrite` that failed or was cancelled while its close_notify is being written. The link's write is held by the test (the override below), so
 * the cancel lands in the middle of the goodbye in every run: a record that may be half out cannot be sent again, and a FIN after
 * it would be read as a clean end, so the link is aborted (the peer sees no close_notify and no FIN) and a second call is not success.
 * The same for a record write that fails (the link refuses it): before, the second call found the TLS engine's outbound done, wrote
 * nothing, and the shutdown the JDK answers ok to on a dead socket made it a success.
 */
class CloseWriteMidGoodbyeTests {
    /** A TLS client over a seat whose raw writes wait for the test once [hold] was called. */
    private class HeldLink(
        config: TcpConfig,
    ) : SeatTcpConnection(config) {
        private var mode: Mode = Mode.Through
        val entered = CompletableDeferred<Unit>()

        suspend fun start(
            channel: SocketChannel,
            to: Dial,
        ) {
            channel.configureBlocking(false)
            seated(TcpSeat(channel, TcpSeat.loops.next { throw it }, unsentLimitOf(channel, scopedReads), chunks = tlsChunks()))
            initTls(to.identity, to.primaryPort, TlsConfig.Insecure, 10.seconds)
        }

        private enum class Mode { Through, Hold, Refuse }

        /** From now, the next raw write says so and never finishes (until it is cancelled). */
        fun hold() {
            mode = Mode.Hold
        }

        /** From now, a raw write is refused by the link. */
        fun refuse() {
            mode = Mode.Refuse
        }

        override suspend fun rawSocketWrite(
            buffer: BaseJvmBuffer,
            timeout: Duration,
        ): Int {
            when (mode) {
                Mode.Through -> Unit
                Mode.Hold -> {
                    entered.complete(Unit)
                    CompletableDeferred<Unit>().await()
                }
                Mode.Refuse -> throw TransportException(TransportFailure.Closed.ConnectionReset())
            }
            return super.rawSocketWrite(buffer, timeout)
        }
    }

    private fun withHeldLink(
        config: TransportConfig = TransportConfig.Default,
        test: suspend CoroutineScope.(HeldLink, RawTlsPeer) -> Unit,
    ): Unit =
        runBlocking(Dispatchers.Default) {
            RawTlsPeer().use { peer ->
                val to = Dial("127.0.0.1", peer.port)
                val handshaking = async(Dispatchers.IO) { peer.accept().also { peer.handshake() } }
                val channel = SocketChannel.open(InetSocketAddress("127.0.0.1", peer.port))
                val link = HeldLink(TcpConfig.client(config.leaked(), tls = TlsConfig.Insecure))
                link.start(channel, to)
                withTimeout(HANG_GUARD) { handshaking.await() }
                test(link, peer)
            }
        }

    private suspend fun noGoodbyeReached(peer: RawTlsPeer) {
        val seen = withContext(Dispatchers.IO) { withTimeout(HANG_GUARD) { peer.readAll() } }
        assertTrue(Seen.CloseNotify !in seen && Seen.Fin !in seen, "the peer saw a goodbye that was never whole: $seen")
    }

    @Test
    fun aGoodbyeCancelledInTheMiddleOfCloseNotifyAbortsTheLinkAndASecondCallIsNotSuccess() =
        withHeldLink { link, peer ->
            link.hold()
            val first = launch(start = CoroutineStart.UNDISPATCHED) { link.closeWrite() }
            // The close_notify is being written and does not finish: this is the middle of the goodbye.
            withTimeout(HANG_GUARD) { link.entered.await() }
            first.cancel()
            withTimeout(HANG_GUARD) { first.join() }
            assertFalse(link.isOpen, "a goodbye cancelled partway left the link open")
            val second = link.closeWrite()
            assertTrue(second.fold({ false }, { true }), "a second closeWrite after a cancelled one is not success: $second")
            noGoodbyeReached(peer)
        }

    @Test
    fun aCloseNotifyTheLinkRefusedAbortsTheLinkAndASecondCallIsNotSuccess() =
        withHeldLink { link, peer ->
            link.refuse()
            val first = link.closeWrite()
            assertTrue(first.fold({ false }, { true }), "the link refused the goodbye: $first")
            assertFalse(link.isOpen, "a goodbye that failed partway left the link open")
            val second = link.closeWrite()
            assertTrue(second.fold({ false }, { true }), "a second closeWrite after a failed one is not success: $second")
            noGoodbyeReached(peer)
        }

    /** A close_notify that cannot leave is given up at the goodbye's limit, as at a close, and the link ends. */
    @Test
    fun aCloseNotifyThePeerNeverTakesIsGivenUpAtTheGoodbyesLimitAndTheLinkEnds() {
        for ((policy, limit) in listOf(Deadline.UntilClosed to GOODBYE_LIMIT, Deadline.Within(2.seconds) to 2.seconds)) {
            val clock = ControlledClock()
            withHeldLink(TransportConfig.Default.withClocks(Clocks(clock, Clocks.System.wall)).withWritePolicy(policy)) { link, peer ->
                link.hold()
                val ending = async(start = CoroutineStart.UNDISPATCHED) { link.closeWrite() }
                withTimeout(HANG_GUARD) { link.entered.await() }
                withTimeout(HANG_GUARD) { clock.awaitSleepUntil(limit) }
                clock.advance(limit)
                val ended = withTimeout(HANG_GUARD) { ending.await() }
                assertTrue(ended.fold({ false }, { true }), "half an alert is no end of our direction: $ended")
                assertFalse(link.isOpen, "a goodbye given up partway left the link open")
                noGoodbyeReached(peer)
            }
        }
    }

    private companion object {
        val HANG_GUARD = 20.seconds
    }
}
