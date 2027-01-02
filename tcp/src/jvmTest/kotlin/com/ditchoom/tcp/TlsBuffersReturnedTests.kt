@file:OptIn(InternalSocketApi::class)

package com.ditchoom.tcp

import com.ditchoom.address.Dial
import com.ditchoom.io.Deadline
import com.ditchoom.io.read
import com.ditchoom.io.write
import com.ditchoom.transport.InternalSocketApi
import com.ditchoom.transport.TransportConfig
import com.ditchoom.transport.bytesOf
import com.ditchoom.transport.consume
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.fail
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * A TLS connection on a factory that frees by hand ([CountingFactory]) gives back every buffer it took, exactly once, whichever
 * way it ends. The peer is [RawTlsPeer], so each ending is exactly what the test says it is.
 */
class TlsBuffersReturnedTests {
    private fun withPeer(block: suspend CoroutineScope.(RawTlsPeer, CountingFactory, TcpConfig) -> Unit) =
        runTestNoTimeSkipping(timeout = 120.seconds) {
            val factory = CountingFactory()
            val config =
                TcpConfig.client(
                    TransportConfig.Default
                        .withBufferFactory(factory)
                        .withConnectTimeout(HANG_GUARD),
                    tls = TlsConfig.Insecure,
                )
            RawTlsPeer().use { peer -> block(peer, factory, config) }
        }

    private suspend fun CoroutineScope.connected(
        peer: RawTlsPeer,
        config: TcpConfig,
    ): TcpConnection {
        val handshaking = async(Dispatchers.IO) { peer.accept().also { peer.handshake() } }
        val client =
            TcpConnection
                .connect(Dial("127.0.0.1", peer.port), config)
                .fold({ it }, { why -> error("no connection: $why") })
        withTimeout(HANG_GUARD) { handshaking.await() }
        return client
    }

    /** Waits for the factory to have everything back: a close under TLS finishes its goodbye in the background. */
    private suspend fun CountingFactory.awaitAllBack(why: String) {
        try {
            withTimeout(HANG_GUARD) { while (outstanding > 0) delay(5.milliseconds) }
        } catch (_: kotlinx.coroutines.TimeoutCancellationException) {
            fail("$why: $outstanding buffers the factory made were never given back")
        }
        assertEquals(0, doubleFrees, "$why: buffers freed twice")
    }

    @Test
    fun aCleanCloseReturnsEveryBuffer() =
        withPeer { peer, factory, config ->
            val client = connected(peer, config)
            client.write(bytesOf("hello")).fold({ }, { error("not sent: $it") })
            client.closeInBackground()
            withContext(Dispatchers.IO) { peer.readAll() }
            factory.awaitAllBack("a clean close")
        }

    @Test
    fun aConnectionThatWasIdleThenClosedReturnsEveryBuffer() =
        withPeer { peer, factory, config ->
            val client = connected(peer, config)
            val reading = async(Dispatchers.Default) { client.read(Deadline.Within(HANG_GUARD)) { consume() } }
            // The read is parked on the peer: an idle connection. Closing it ends the read.
            delay(200.milliseconds)
            client.closeInBackground()
            withTimeout(HANG_GUARD) { reading.await() }
            factory.awaitAllBack("an idle connection that closed")
        }

    @Test
    fun anAbortReturnsEveryBuffer() =
        withPeer { peer, factory, config ->
            val client = connected(peer, config)
            client.write(bytesOf("cut")).fold({ }, { error("not sent: $it") })
            client.abort()
            factory.awaitAllBack("an abort")
        }

    @Test
    fun aPeerThatResetReturnsEveryBuffer() =
        withPeer { peer, factory, config ->
            val client = connected(peer, config)
            peer.reset()
            client.read(Deadline.Within(HANG_GUARD)) { consume() }
            client.closeInBackground()
            factory.awaitAllBack("a peer reset")
        }

    @Test
    fun aRecordThatFailedItsCheckReturnsEveryBuffer() =
        withPeer { peer, factory, config ->
            val client = connected(peer, config)
            val reading = async(Dispatchers.Default) { client.read(Deadline.Within(HANG_GUARD)) { consume() } }
            peer.sendGarbageRecord()
            withTimeout(HANG_GUARD) { reading.await() }
            client.closeInBackground()
            factory.awaitAllBack("a record that failed its check")
        }

    @Test
    fun aFailedHandshakeReturnsEveryBuffer() =
        withPeer { peer, factory, config ->
            val accepting = async(Dispatchers.IO) { peer.accept().also { peer.awaitBytes() } }
            val client = TcpConnection.allocate(config)
            val opening = async(Dispatchers.Default) { runCatching { client.open(Dial("127.0.0.1", peer.port)) } }
            withTimeout(HANG_GUARD) { accepting.await() }
            peer.reset()
            withTimeout(HANG_GUARD) { opening.await() }.exceptionOrNull() ?: error("the handshake did not fail")
            client.close()
            factory.awaitAllBack("a failed handshake")
        }

    @Test
    fun aCancelledDialReturnsEveryBuffer() =
        withPeer { peer, factory, config ->
            val accepting = async(Dispatchers.IO) { peer.accept().also { peer.awaitBytes() } }
            val client = TcpConnection.allocate(config)
            val opening = async(Dispatchers.Default) { runCatching { client.open(Dial("127.0.0.1", peer.port)) } }
            withTimeout(HANG_GUARD) { accepting.await() }
            // The ClientHello is out and unanswered: the dial is in its handshake.
            opening.cancelAndJoin()
            client.close()
            factory.awaitAllBack("a cancelled dial")
        }

    private companion object {
        val HANG_GUARD = 60.seconds
    }
}
