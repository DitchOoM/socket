@file:OptIn(InternalSocketApi::class, kotlinx.cinterop.ExperimentalForeignApi::class)

package com.ditchoom.tcp

import com.ditchoom.address.Dial
import com.ditchoom.io.Deadline
import com.ditchoom.io.read
import com.ditchoom.io.write
import com.ditchoom.leakkit.leaked
import com.ditchoom.outcome.End
import com.ditchoom.outcome.Failure
import com.ditchoom.outcome.orReturn
import com.ditchoom.transport.InternalSocketApi
import com.ditchoom.transport.TransportConfig
import com.ditchoom.transport.bytesOf
import kotlinx.cinterop.alloc
import kotlinx.cinterop.convert
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.ptr
import kotlinx.cinterop.value
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeout
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * A graceful TLS close loses nothing, even with bytes the peer sent that this side never read: closing with them unread resets
 * the connection, and the peer's stack may throw away our data and our close_notify. The order is forced: the peer's bytes sit
 * unread in our kernel (asked of the kernel, not waited for), we write and close, and only then does the peer read: every byte,
 * then the close_notify as a clean end (not a connection that ended without one, and not a reset).
 */
class CloseLosesNothingTlsTests {
    /** What a peer read until the read ended: the bytes, and what ended it. */
    private data class Seen(
        val bytes: Int,
        val end: Failure,
    )

    private suspend fun TcpConnection.readUntilEnd(): Seen {
        var total = 0
        while (true) {
            val chunk = read(Deadline.Within(30.seconds)) { copy() }.fold({ it }, { return Seen(total, it) })
            total += chunk.remaining()
            chunk.freeNativeMemory()
        }
    }

    /** Returns once at least [atLeast] bytes sit in [socket]'s kernel receive queue, unread. */
    private suspend fun awaitUnread(
        socket: TcpConnection,
        atLeast: Int,
    ) {
        withTimeout(HANG_GUARD) { while (unread(socket) < atLeast) delay(1.milliseconds) }
    }

    private fun unread(socket: TcpConnection): Int {
        val ask = { fd: Int ->
            memScoped {
                val queued = alloc<kotlinx.cinterop.IntVar>()
                check(platform.posix.ioctl(fd, FIONREAD.convert(), queued.ptr) == 0) { "ioctl(FIONREAD) failed" }
                queued.value
            }
        }
        return socket.askDescriptor(ask)
    }

    @Test
    fun aTlsClientClosedWithUnreadBytesDeliversEverythingThenTheCloseNotify() =
        runTestNoTimeSkipping(timeout = 120.seconds) {
            val closed = CompletableDeferred<Unit>()
            val seen = CompletableDeferred<Seen>()
            withTlsServer(
                CloseLosesNothingTlsTests::class,
                handler = {
                    write(bytesOf("x".repeat(UNREAD))).fold({ }, { error("not sent: $it") })
                    closed.await()
                    seen.complete(readUntilEnd())
                    closeInBackground()
                },
            ) { port ->
                val client =
                    TcpConnection
                        .connect(
                            Dial("127.0.0.1", port),
                            TcpConfig.client(
                                TransportConfig.Default
                                    .leaked()
                                    .withConnectTimeout(10.seconds),
                                tls = TlsConfig.Insecure,
                            ),
                        ).orReturn { error("no connection: $it") }
                awaitUnread(client, UNREAD)
                client.write(bytesOf("hello, goodbye")).fold({ }, { error("not sent: $it") })
                client.closeInBackground()
                closed.complete(Unit)
                assertEquals(Seen(14, End.PeerFinished), withTimeout(HANG_GUARD) { seen.await() })
            }
        }

    @Test
    fun aTlsAcceptedSocketClosedWithUnreadBytesDeliversEverythingThenTheCloseNotify() =
        runTestNoTimeSkipping(timeout = 120.seconds) {
            val closed = CompletableDeferred<Unit>()
            // The server's handshake may read ahead: only what comes after it lies in the kernel.
            val accepted = CompletableDeferred<Unit>()
            withTlsServer(
                CloseLosesNothingTlsTests::class,
                handler = {
                    accepted.complete(Unit)
                    awaitUnread(this, UNREAD)
                    write(bytesOf("hello, goodbye")).fold({ }, { error("not sent: $it") })
                    closeInBackground()
                    closed.complete(Unit)
                },
            ) { port ->
                val peer =
                    TcpConnection
                        .connect(
                            Dial("127.0.0.1", port),
                            TcpConfig.client(
                                TransportConfig.Default
                                    .leaked()
                                    .withConnectTimeout(10.seconds),
                                tls = TlsConfig.Insecure,
                            ),
                        ).orReturn { error("no connection: $it") }
                try {
                    withTimeout(HANG_GUARD) { accepted.await() }
                    peer.write(bytesOf("x".repeat(UNREAD))).fold({ }, { error("not sent: $it") })
                    withTimeout(HANG_GUARD) { closed.await() }
                    assertEquals(Seen(14, End.PeerFinished), withTimeout(HANG_GUARD) { peer.readUntilEnd() })
                } finally {
                    peer.closeInBackground()
                }
            }
        }

    private companion object {
        val HANG_GUARD = 60.seconds
        const val UNREAD = 2_000
        const val FIONREAD = 0x541B // linux/sockios.h
    }
}
