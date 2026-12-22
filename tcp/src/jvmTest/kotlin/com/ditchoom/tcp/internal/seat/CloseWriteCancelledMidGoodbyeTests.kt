@file:OptIn(com.ditchoom.io.InternalIoApi::class, com.ditchoom.transport.InternalSocketApi::class)

package com.ditchoom.tcp.internal.seat

import com.ditchoom.address.Dial
import com.ditchoom.buffer.BaseJvmBuffer
import com.ditchoom.leakkit.leaked
import com.ditchoom.tcp.RawTlsPeer
import com.ditchoom.tcp.RawTlsPeer.Seen
import com.ditchoom.tcp.TcpConfig
import com.ditchoom.tcp.TlsConfig
import com.ditchoom.transport.TransportConfig
import kotlinx.coroutines.CompletableDeferred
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
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/**
 * A `closeWrite` cancelled while its close_notify is being written. The link's write is held by the test (the override below), so
 * the cancel lands in the middle of the goodbye in every run: a record that may be half out cannot be sent again, and a FIN after
 * it would be read as a clean end, so the link is aborted (the peer sees no close_notify and no FIN) and a second call is not success.
 */
class CloseWriteCancelledMidGoodbyeTests {
    /** A TLS client over a seat whose raw writes wait for the test once [hold] was called. */
    private class HeldLink(
        config: TcpConfig,
    ) : SeatTcpConnection(config) {
        private var holding = false
        val entered = CompletableDeferred<Unit>()

        suspend fun start(
            channel: SocketChannel,
            to: Dial,
        ) {
            channel.configureBlocking(false)
            seated(TcpSeat(channel, TcpSeat.loops.next(), unsentLimitOf(channel, scopedReads), tlsChunks()))
            initTls(to.identity, to.primaryPort, TlsConfig.Insecure, 10.seconds)
        }

        /** From now, the next raw write says so and never finishes (until it is cancelled). */
        fun hold() {
            holding = true
        }

        override suspend fun rawSocketWrite(
            buffer: BaseJvmBuffer,
            timeout: Duration,
        ): Int {
            if (holding) {
                entered.complete(Unit)
                CompletableDeferred<Unit>().await()
            }
            return super.rawSocketWrite(buffer, timeout)
        }
    }

    @Test
    fun aGoodbyeCancelledInTheMiddleOfCloseNotifyAbortsTheLinkAndASecondCallIsNotSuccess(): Unit =
        runBlocking(Dispatchers.Default) {
            RawTlsPeer().use { peer ->
                val to = Dial("127.0.0.1", peer.port)
                val handshaking = async(Dispatchers.IO) { peer.accept().also { peer.handshake() } }
                val channel = SocketChannel.open(InetSocketAddress("127.0.0.1", peer.port))
                val link = HeldLink(TcpConfig.client(TransportConfig.Default.leaked(), tls = TlsConfig.Insecure))
                link.start(channel, to)
                withTimeout(HANG_GUARD) { handshaking.await() }
                link.hold()
                val first = launch(start = CoroutineStart.UNDISPATCHED) { link.closeWrite() }
                // The close_notify is being written and does not finish: this is the middle of the goodbye.
                withTimeout(HANG_GUARD) { link.entered.await() }
                first.cancel()
                withTimeout(HANG_GUARD) { first.join() }
                assertFalse(link.isOpen, "a goodbye cancelled partway left the link open")
                val second = link.closeWrite()
                assertTrue(second.fold({ false }, { true }).not(), "a second closeWrite after a cancelled one is not success: $second")
                val seen = withContext(Dispatchers.IO) { withTimeout(HANG_GUARD) { peer.readAll() } }
                assertTrue(Seen.CloseNotify !in seen && Seen.Fin !in seen, "the peer saw a goodbye that was never whole: $seen")
                assertEquals(1, seen.count { it == Seen.Reset || it == Seen.EndWithoutCloseNotify }, "the link ends as a cut: $seen")
            }
        }

    private companion object {
        val HANG_GUARD = 60.seconds
    }
}
