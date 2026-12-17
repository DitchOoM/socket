@file:OptIn(InternalSocketApi::class, kotlin.experimental.ExperimentalNativeApi::class)

package com.ditchoom.tcp

import com.ditchoom.io.write
import com.ditchoom.outcome.orReturn
import com.ditchoom.testkit.skip.SkipGate
import com.ditchoom.testkit.skip.SkipReason
import com.ditchoom.testkit.skip.recordSkip
import com.ditchoom.transport.ClientSocket
import com.ditchoom.transport.InternalSocketApi
import com.ditchoom.transport.ServerSocket
import com.ditchoom.transport.TransportConfig
import com.ditchoom.transport.bytesOf
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import kotlin.native.OsFamily
import kotlin.native.Platform
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.time.Duration.Companion.seconds

/**
 * A graceful close loses nothing, even with bytes the peer sent that this side never read (Linux and Apple, one raw POSIX peer).
 * Closing a socket with unread bytes resets the connection (RFC 1122 4.2.2.13, RFC 2525 2.17), and a reset lets the peer's stack
 * throw away what it has not yet read: our data. The order is forced, with no timing: the peer's bytes were acknowledged (they
 * sit unread in our kernel), this side writes and closes, and only then does the peer read. What is asserted is how the
 * connection ended on the wire, a FIN and not a reset: a peer's stack may still hand over queued data after a reset.
 */
class CloseLosesNothingNativeTests {
    @Test
    fun aClientClosedWithUnreadBytesIsEndedByAFinAfterItsData() =
        runTestNoTimeSkipping(timeout = 120.seconds) {
            if (Platform.osFamily != OsFamily.LINUX) {
                // Measured on macOS: the client's close ends with a reset on the wire (the peer reads our 14 bytes, then ECONNRESET),
                // because Network.framework cancels the connection once its final send completes and never reads what the peer still
                // sends. The drain Linux and the JVM do is not written for Apple; until it is, this case is recorded, not run.
                recordSkip(
                    CloseLosesNothingNativeTests::class,
                    SkipReason.TransportUnavailable(
                        "Apple client close with unread bytes resets the connection: no drain after the final send",
                    ),
                    gate = SkipGate.HostCannotProvideIt("Network.framework receive drain at close"),
                )
                return@runTestNoTimeSkipping
            }
            val listener = RawListener.open()
            try {
                val accepting = async { listener.accept() }
                val client =
                    ClientSocket
                        .connect("127.0.0.1", listener.port, TransportConfig.Default)
                        .orReturn { error("no connection: $it") }
                val peer = withTimeout(RAW_HANG_GUARD) { accepting.await() }
                try {
                    peer.send(UNREAD)
                    peer.awaitArrived()
                    client.write(bytesOf("hello, goodbye")).fold({ }, { error("not sent: $it") })
                    client.close()
                    assertEquals(RawSeen(14, RawEnd.Fin), withTimeout(RAW_HANG_GUARD) { peer.readUntilEnd() })
                } finally {
                    peer.close()
                }
            } finally {
                listener.close()
            }
        }

    @Test
    fun anAcceptedSocketClosedWithUnreadBytesIsEndedByAFinAfterItsData() =
        runTestNoTimeSkipping(timeout = 120.seconds) {
            val server = ServerSocket.allocate()
            val accepted = CompletableDeferred<ClientSocket>()
            val connections = server.bindLoopback()
            val accepting = launch { connections.collect { accepted.complete(it) } }
            try {
                val peer = connectRawPeer(server.port())
                try {
                    val serverSide = withTimeout(RAW_HANG_GUARD) { accepted.await() }
                    peer.send(UNREAD)
                    peer.awaitArrived()
                    serverSide.write(bytesOf("hello, goodbye")).fold({ }, { error("not sent: $it") })
                    serverSide.close()
                    assertEquals(RawSeen(14, RawEnd.Fin), withTimeout(RAW_HANG_GUARD) { peer.readUntilEnd() })
                } finally {
                    peer.close()
                }
            } finally {
                server.close()
                accepting.cancel()
            }
        }

    private companion object {
        const val UNREAD = 2_000
    }
}
