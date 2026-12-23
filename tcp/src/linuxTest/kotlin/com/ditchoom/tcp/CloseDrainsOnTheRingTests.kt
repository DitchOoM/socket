@file:OptIn(InternalSocketApi::class, InternalIoApi::class, ExperimentalSansIoApi::class)

package com.ditchoom.tcp

import com.ditchoom.address.Dial
import com.ditchoom.io.Clocks
import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.loop.uring.IoUringManager
import com.ditchoom.io.loop.uring.expiryAfter
import com.ditchoom.io.write
import com.ditchoom.outcome.orReturn
import com.ditchoom.sansio.Clock
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.Nanos
import com.ditchoom.tcp.internal.seat.GOODBYE_LIMIT
import com.ditchoom.transport.InternalSocketApi
import com.ditchoom.transport.TransportConfig
import com.ditchoom.transport.bytesOf
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.IntVar
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.alloc
import kotlinx.cinterop.allocArray
import kotlinx.cinterop.convert
import kotlinx.cinterop.get
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.ptr
import kotlinx.cinterop.reinterpret
import kotlinx.cinterop.sizeOf
import kotlinx.cinterop.usePinned
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import platform.posix.AF_UNIX
import platform.posix.SOCK_STREAM
import platform.posix.close
import platform.posix.socketpair
import kotlin.concurrent.AtomicInt
import kotlin.concurrent.AtomicLong
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * What a graceful close does on the ring once the FIN is sent: it reads and drops what the peer still sends, holds the
 * descriptor until the peer's end, an abort or the goodbye's limit on the connection's own clock, and never a thread.
 * The peers are raw POSIX sockets, so what is asserted is on the wire.
 */
class CloseDrainsOnTheRingTests {
    /** Moves only when a test moves it. */
    private class SteppedClock : Clock {
        private val time = AtomicLong(0)

        override fun now(): Nanos = Nanos(time.value)

        override suspend fun sleepUntil(time: Nanos) {
            while (now().raw < time.raw) delay(1.milliseconds)
        }

        fun advance(by: Duration) {
            time.addAndGet(by.inWholeNanoseconds)
        }
    }

    private fun steppedConfig(clock: SteppedClock) = TransportConfig.Default.withClocks(Clocks(clock, Clocks.System.wall))

    /** The library says when every close that began has ended (its descriptor closed and uncounted); the guard only bounds a hang. */
    private suspend fun awaitCount(expected: Int) {
        withTimeout(HANG_GUARD) { IoUringManager.awaitClosesEnded() }
        assertEquals(expected, IoUringManager.activeSockets, "a close ended with its socket still counted open")
    }

    @Test
    fun anAbortDuringTheDrainResetsAtOnce() =
        runTestNoTimeSkipping(timeout = 120.seconds) {
            val before = IoUringManager.activeSockets
            val listener = RawListener.open()
            try {
                val accepting = async { listener.accept() }
                val client =
                    TcpConnection
                        .connect(Dial("127.0.0.1", listener.port), TransportConfig.Default)
                        .orReturn { error("no connection: $it") }
                val peer = withTimeout(HANG_GUARD) { accepting.await() }
                try {
                    peer.send(UNREAD)
                    peer.awaitArrived()
                    client.write(bytesOf("hello, goodbye")).fold({ }, { error("not sent: $it") })
                    client.close()
                    // The peer holds its end open and reads until our FIN: the drain is running, the descriptor still ours, no reset on the wire.
                    assertEquals(RawSeen(14, RawEnd.Fin), withTimeout(HANG_GUARD) { peer.readUntilEnd() })
                    assertEquals(before + 1, IoUringManager.activeSockets, "the descriptor closed before the peer's end")
                    assertFalse(peer.tornDown(), "the connection was reset before any abort")
                    client.abort()
                    // The reset reaches the peer (an error or a hang-up is reported with no events asked): waited for, not slept for.
                    assertTrue(peer.tornDown(HANG_GUARD), "an abort during the drain left the connection up")
                    awaitCount(before)
                } finally {
                    peer.close()
                }
            } finally {
                listener.close()
            }
        }

    /** The order an abort on another thread can take: the drain is published, aborted, and only then started. */
    @OptIn(ExperimentalForeignApi::class)
    @Test
    fun anAbortBeforeTheDrainStartsStillEndsItOnceAsAReset() =
        runTestNoTimeSkipping(timeout = 120.seconds) {
            memScoped {
                val pair = allocArray<IntVar>(2)
                assertEquals(0, socketpair(AF_UNIX, SOCK_STREAM, 0, pair))
                try {
                    val endings = Channel<Boolean>(Channel.UNLIMITED)
                    val drain = CloseDrain(pair[0], expiryAfter(HANG_GUARD, Clocks.System.marks)) { reset -> endings.trySend(reset) }
                    drain.abort()
                    drain.start()
                    assertTrue(withTimeout(HANG_GUARD / 2) { endings.receive() }, "the abort was lost: the drain ended as a graceful close")
                    drain.abort()
                    assertTrue(endings.tryReceive().isFailure, "the drain ended twice")
                } finally {
                    close(pair[0])
                    close(pair[1])
                }
            }
        }

    /** Jumps by [by] right after its read number [read]: a clock that moves between two reads of one decision, forced. */
    private class JumpingClock(
        private val read: Int,
        private val by: Duration,
    ) : Clock {
        private val reads = AtomicInt(0)

        override fun now(): Nanos = Nanos(if (reads.incrementAndGet() > read) by.inWholeNanoseconds else 0L)

        /** The ring asks a mark whether it has passed; nothing sleeps on this clock. */
        override suspend fun sleepUntil(time: Nanos): Unit = error("nothing sleeps on this clock")
    }

    /**
     * The limit is one moment, fixed when the drain begins. A clock that passes it between any two of the drain's reads ends the
     * drain; a deadline measured afresh from the second read would move past the jump, and the descriptor would stay open.
     */
    @OptIn(ExperimentalForeignApi::class)
    @Test
    fun aClockThatPassesTheLimitBetweenTwoReadsStillEndsTheDrain() =
        runTestNoTimeSkipping(timeout = 120.seconds) {
            for (read in 1..4) {
                memScoped {
                    val pair = allocArray<IntVar>(2)
                    assertEquals(0, socketpair(AF_UNIX, SOCK_STREAM, 0, pair))
                    try {
                        val endings = Channel<Boolean>(Channel.UNLIMITED)
                        val marks = Clocks(JumpingClock(read, GOODBYE_LIMIT), Clocks.System.wall).marks
                        CloseDrain(pair[0], expiryAfter(GOODBYE_LIMIT, marks)) { reset -> endings.trySend(reset) }.start()
                        assertEquals(
                            false,
                            withTimeoutOrNull(JUMP_GUARD) { endings.receive() },
                            "the clock passed the limit after read $read and the drain never ended",
                        )
                    } finally {
                        close(pair[1])
                        close(pair[0])
                    }
                }
            }
        }

    /**
     * The alert of a TLS close took the whole limit, so the drain has none left, and bytes the peer sent are unread: they are dropped
     * all the same, so the close is a FIN and the peer, which had stopped reading, still gets the tail that waits in our send queue.
     * Without that the kernel resets and throws the tail away.
     */
    @OptIn(ExperimentalForeignApi::class)
    @Test
    fun aDrainWithNothingLeftOfItsLimitStillLosesNothingOfOurs() =
        runTest {
            val listener = RawListener.open()
            try {
                val ours = connectedDescriptor(listener.port)
                val peer = listener.accept()
                try {
                    // More than one receive of the drain takes.
                    peer.send(UNREAD_MORE_THAN_ONE_RECEIVE)
                    peer.awaitArrived()
                    val sent = sendUntilFull(ours)
                    platform.posix.shutdown(ours, platform.posix.SHUT_WR)
                    val ended = CompletableDeferred<Boolean>()
                    CloseDrain(ours, expiryAfter(Duration.ZERO, Clocks.System.marks)) { reset ->
                        close(ours)
                        ended.complete(reset)
                    }.start()
                    assertFalse(ended.await(), "nobody asked for a reset")
                    assertEquals(RawSeen(sent, RawEnd.Fin), peer.readUntilEnd())
                } finally {
                    peer.close()
                }
            } finally {
                listener.close()
            }
        }

    /** Sends on [fd] until the peer, which reads nothing, and our own queue hold all they can. Returns how many bytes went in. */
    @OptIn(ExperimentalForeignApi::class)
    private fun sendUntilFull(fd: Int): Int {
        var sent = 0
        ByteArray(64 * 1024).usePinned {
            while (true) {
                val n = platform.posix.send(fd, it.addressOf(0), (64 * 1024).convert(), platform.posix.MSG_DONTWAIT).toInt()
                if (n <= 0) return sent
                sent += n
            }
        }
    }

    @OptIn(ExperimentalForeignApi::class)
    private fun connectedDescriptor(port: Int): Int =
        memScoped {
            val fd = platform.posix.socket(platform.posix.AF_INET, SOCK_STREAM, 0)
            val address = alloc<platform.posix.sockaddr_in>()
            address.sin_family = platform.posix.AF_INET.convert()
            address.sin_addr.s_addr = 0x0100007Fu // 127.0.0.1, little-endian host
            address.sin_port = (((port and 0xFF) shl 8) or (port shr 8)).convert()
            val size = sizeOf<platform.posix.sockaddr_in>()
            check(platform.posix.connect(fd, address.ptr.reinterpret(), size.convert()) == 0) { "connect failed" }
            fd
        }

    @Test
    fun aPeerThatNeverEndsLosesItsConnectionAtTheLimitOnTheConfigsClock() =
        runTestNoTimeSkipping(timeout = 120.seconds) {
            val before = IoUringManager.activeSockets
            val clock = SteppedClock()
            val listener = RawListener.open()
            try {
                val accepting = async { listener.accept() }
                val client =
                    TcpConnection
                        .connect(Dial("127.0.0.1", listener.port), steppedConfig(clock))
                        .orReturn { error("no connection: $it") }
                val peer = withTimeout(HANG_GUARD) { accepting.await() }
                try {
                    client.close()
                    assertEquals(RawSeen(0, RawEnd.Fin), withTimeout(HANG_GUARD) { peer.readUntilEnd() })
                    // A second later by the wall is nothing: the limit is on the config's clock, which has not moved.
                    delay(1.seconds)
                    assertEquals(before + 1, IoUringManager.activeSockets, "the descriptor closed before the limit")
                    // What the peer still sends is read and dropped, and acknowledged.
                    peer.send(100)
                    peer.awaitArrived()
                    clock.advance(GOODBYE_LIMIT)
                    awaitCount(before)
                    // Closed for good: the reset is here already, or a byte sent to it meets one.
                    assertTrue(peer.isGone(HANG_GUARD), "the descriptor stayed open past the limit")
                } finally {
                    peer.close()
                }
            } finally {
                listener.close()
            }
        }

    @Test
    fun manyClosesAtOnceReturnAtOnceAndEveryDescriptorGoesAtTheLimit() =
        runTestNoTimeSkipping(timeout = 120.seconds) {
            val before = IoUringManager.activeSockets
            val clock = SteppedClock()
            val listener = RawListener.open(backlog = CONNECTIONS)
            try {
                // The backlog holds the connections, so every client is connected before any peer accepts.
                val clients =
                    List(CONNECTIONS) {
                        TcpConnection
                            .connect(Dial("127.0.0.1", listener.port), steppedConfig(clock))
                            .orReturn { error("no connection: $it") }
                    }
                val peers = List(CONNECTIONS) { listener.accept() }
                try {
                    clients.forEach { it.close() }
                    // Each peer sees the FIN and then holds its end open: every connection is draining.
                    peers.map { async { it.readUntilEnd() } }.awaitAll().forEach { assertEquals(RawSeen(0, RawEnd.Fin), it) }
                    assertEquals(before + CONNECTIONS, IoUringManager.activeSockets, "a descriptor closed before the limit")
                    clock.advance(GOODBYE_LIMIT)
                    awaitCount(before)
                } finally {
                    peers.forEach { it.close() }
                }
            } finally {
                listener.close()
            }
        }

    private companion object {
        val HANG_GUARD = 60.seconds

        /** Many of the ring's one-second slices, after which it reads every deadline again. */
        val JUMP_GUARD = 20.seconds
        const val UNREAD = 2_000
        const val UNREAD_MORE_THAN_ONE_RECEIVE = 40_000
        const val CONNECTIONS = 64
    }
}
