package com.ditchoom.quic.quiche.core.loop

import com.ditchoom.io.loop.Nanos
import com.ditchoom.quic.quiche.QuicRole
import com.ditchoom.quic.quiche.core.testing.EchoClient
import com.ditchoom.quic.quiche.core.testing.EchoStack
import com.ditchoom.quic.quiche.core.testing.EchoWindow
import com.ditchoom.quic.quiche.core.testing.LinkEcho
import com.ditchoom.quic.quiche.core.testing.allocationSamples
import com.ditchoom.quic.quiche.core.testing.assumeNativeStack
import com.ditchoom.quic.quiche.core.testing.withDescriptorsAbove127
import com.ditchoom.quic.quiche.core.time.LoopClock
import com.ditchoom.quic.quiche.core.time.MonotonicClock
import com.ditchoom.quic.quiche.core.udp.Granted
import com.ditchoom.quic.quiche.core.udp.SocketReport
import com.ditchoom.quic.quiche.core.udp.listForFailures
import com.ditchoom.testkit.flight.recordedBlocking
import com.ditchoom.testshared.AllocationWindows
import com.ditchoom.trace.LoopTally
import java.net.InetSocketAddress
import java.nio.channels.DatagramChannel
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds

/**
 * What the loop thread allocates per datagram it receives and sends, measured with the JVM's per-thread allocation
 * counter after warm-up. The connection's quiche echoes from preallocated memory, so anything counted is the loop's,
 * the connection's and the socket implementation's own.
 *
 * The test first holds 160 descriptors, so its sockets sit above 127 as a server's do (design 9.3):
 * the JDK selector's `fdToKey.get(fd)` boxes every descriptor above 127, one `Integer` per ready key. A worker that
 * happened to have fewer open passed, one with more failed (Apple FFM: 16 B per echo). On the JDK stack the gate is
 * that boxing and nothing else: the native stack of design 9.1 takes its place and the gate returns to zero.
 */
class LoopAllocationTests {
    @Test
    fun theLoopAllocatesNothingPerEchoedDatagramButTheJdkSelectorsBoxing() =
        recordedBlocking {
            withDescriptorsAbove127 { measure(Stack.Jdk) }
        }

    @Test
    fun onTheNativeStackTheLoopAllocatesNothingPerEchoedDatagram() {
        assumeNativeStack()
        recordedBlocking { withDescriptorsAbove127 { measure(Stack.Native) } }
    }

    /**
     * quiche stamps one datagram [HOLD] past the turn's clock reading, as it does when the loop stalls more than the
     * pacing allowance between the two (CI, Apple FFM and JNI: a `ConnTimer` lambda on the echo's loop thread). The
     * connection holds its sending and arms its deadline for the first time, mid-traffic; that arming allocates nothing.
     * A first echo runs the same hold so that every class on its path is loaded before the measured one; a measured
     * echo that had to send a datagram again is discarded and run afresh.
     */
    @Test
    fun onTheNativeStackAConnectionsFirstPacingHoldAllocatesNothing() {
        assumeNativeStack()
        recordedBlocking {
            heldEcho(AheadOnce(), HeldRun.LoadsClasses)
            var discarded = 0
            while (heldEcho(AheadOnce(), HeldRun.Measured) is EchoWindow.Resent) {
                discarded++
                println("[core-loop] held echo: a measured window sent a datagram again and was discarded ($discarded)")
                assertTrue(discarded < MAX_DISCARDED, "every one of $MAX_DISCARDED measured held echoes lost a datagram")
            }
        }
    }

    private enum class HeldRun { LoadsClasses, Measured }

    /** A stamp clock that reads one datagram [HOLD] ahead, once [hold] is called; every other one on the loop's clock. */
    private class AheadOnce : LoopClock {
        private val state = AtomicInteger(OFF)

        fun hold() = state.set(ARMED)

        fun held(): Boolean = state.get() == SPENT

        override fun now(): Nanos =
            if (state.compareAndSet(ARMED, SPENT)) Nanos(MonotonicClock.now().value + HOLD.inWholeNanoseconds) else MonotonicClock.now()

        private companion object {
            const val OFF = 0
            const val ARMED = 1
            const val SPENT = 2
        }
    }

    private fun heldEcho(
        stamp: AheadOnce,
        run: HeldRun,
    ): EchoWindow {
        val channel = DatagramChannel.open()
        val echo = LinkEcho(HELD_NAME, EchoStack.Native, stamp = stamp)
        EchoClient.connectedTo(channel, echo.address)
        listedForFailures(channel, QuicRole.Client)
        echo.start(channel.localAddress as InetSocketAddress)
        val client = EchoClient(channel)
        try {
            client.echoes(WARM_UP)
            // A TOTAL, once, by design: the connection's first pacing hold happens once, so this window is the first-use cost the test
            // is about (HeldRun.LoadsClasses says what it may load), and no round of it can be repeated.
            lateinit var window: EchoWindow
            val allocated =
                AllocationWindows.totalOfOneRunOn(echo.thread.id) {
                    stamp.hold()
                    window = client.echoes(HELD_WINDOW)
                }
            when (window) {
                is EchoWindow.Resent -> return window
                is EchoWindow.Clean -> Unit
            }
            assertTrue(stamp.held(), "quiche stamped a datagram ahead in the window")
            when (run) {
                HeldRun.LoadsClasses -> Unit
                HeldRun.Measured ->
                    assertEquals(0L, allocated, "the loop thread allocated over a window with the connection's first pacing hold")
            }
            return window
        } finally {
            val counts = closedCounts(echo.loop)
            echo.thread.join(5_000)
            client.close()
            channel.close()
            println("[core-loop] held echo: $client; ${counts.line()}")
        }
    }

    private enum class Stack { Jdk, Native }

    private class Running(
        val loop: Loop,
        val thread: Thread,
    )

    private fun measure(stack: Stack) {
        val channel = DatagramChannel.open()
        val echo =
            when (stack) {
                Stack.Jdk -> {
                    val jdk = LinkEcho(LOOP_NAME, EchoStack.Jdk)
                    EchoClient.connectedTo(channel, jdk.address)
                    jdk.start(channel.localAddress as InetSocketAddress)
                    Running(jdk.loop, jdk.thread)
                }
                Stack.Native -> {
                    val native = nativeEchoAbove127()
                    EchoClient.connectedTo(channel, native.address)
                    native.start(channel.localAddress as InetSocketAddress)
                    Running(native.loop, native.thread)
                }
            }
        listedForFailures(channel, QuicRole.Client)
        val client = EchoClient(channel)
        var bytes = 0L
        var waits = 0L
        var nanos = 0L
        var discarded = 0
        val sites = HashMap<String, Long>()
        try {
            client.echoes(WARM_UP)
            val recording = jdk.jfr.Recording()
            recording.enable("jdk.ObjectAllocationSample").with("throttle", "1000000/s").withStackTrace()
            recording.start()
            // Only windows in which no datagram was sent again are counted: a resend is an echo the window did not ask for.
            var clean = 0
            // The loop thread's smallest clean window: a one-off charged to it in one window is no cost per echo.
            val windows = AllocationWindows.Tally()
            while (clean < WINDOWS) {
                val waitsBefore = echo.loop.counts.waits
                val started = System.nanoTime()
                var ended = started
                val counted =
                    windows.windowIfOn(echo.thread.id) {
                        when (client.echoes(WINDOW)) {
                            is EchoWindow.Clean -> {
                                ended = System.nanoTime()
                                true
                            }
                            is EchoWindow.Resent -> false
                        }
                    }
                if (counted) {
                    nanos += ended - started
                    waits += echo.loop.counts.waits - waitsBefore
                    clean++
                } else {
                    discarded++
                    assertTrue(
                        discarded <= MAX_DISCARDED,
                        "more than $MAX_DISCARDED windows of $WINDOW echoes lost a datagram: $client",
                    )
                }
            }
            bytes = windows.smallest * WINDOWS
            recording.stop()
            val dump =
                java.nio.file.Files
                    .createTempFile("core-loop", ".jfr")
            recording.dump(dump)
            allocationSamples(dump) { it == LOOP_NAME }.forEach { e ->
                val frames =
                    e.stackTrace?.frames.orEmpty().take(6).joinToString(" < ") {
                        "${it.method.type.name.substringAfterLast('.')}.${it.method.name}"
                    }
                // Which thread of that name: the echo's own loop thread is [echo.thread]'s id.
                sites.merge("[tid ${e.thread?.javaThreadId}] ${e.getClass("objectClass").name} @ $frames", e.getLong("weight"), Long::plus)
            }
        } finally {
            val counts = closedCounts(echo.loop)
            client.close()
            channel.close()
            println("[core-loop] %s stack echo: %s; %s".format(stack, client, counts.line()))
        }
        // The sampled sites span the discarded windows too: their echoes take the same path.
        val sampled = (WINDOWS + discarded) * WINDOW
        val whereFrom =
            sites.entries
                .sortedByDescending { it.value }
                .take(
                    6,
                ).joinToString("\n") { "  ${it.value / sampled} B/echo ${it.key}" }
        val perEcho = bytes.toDouble() / MEASURED
        val wakesPerEcho = waits.toDouble() / MEASURED
        println(
            "[core-loop] %s stack: loop thread allocates %.1f bytes per echo, %.2f wakes; round trip %.1f µs; %d windows of %d discarded for a resend"
                .format(
                    stack,
                    perEcho,
                    wakesPerEcho,
                    nanos / 1_000.0 / MEASURED,
                    discarded,
                    WINDOW,
                ),
        )
        when (stack) {
            Stack.Native -> {
                assertTrue(
                    sites.isEmpty(),
                    "the loop thread (tid ${echo.thread.id}) allocated on the native stack; live threads of its name: %s\n%s"
                        .format(
                            Thread
                                .getAllStackTraces()
                                .keys
                                .filter { it.name == LOOP_NAME }
                                .map { it.id },
                            whereFrom,
                        ),
                )
                assertTrue(perEcho < 1.0, "the loop thread allocated %.1f bytes per echoed datagram:\n%s".format(perEcho, whereFrom))
                return
            }
            Stack.Jdk -> Unit
        }
        val notTheSelectorsBoxing = sites.keys.filterNot { it.substringAfter("] ").startsWith(BOXED_KEY) && it.contains(SELECTOR_FRAME) }
        assertTrue(
            notTheSelectorsBoxing.isEmpty(),
            "the loop thread allocated at a site other than the JDK selector's boxing:\n%s".format(whereFrom),
        )
        assertTrue(
            perEcho < BOXED_INTEGER_BYTES * wakesPerEcho + 1.0,
            "the loop thread allocated %.1f bytes per echoed datagram, over one boxed descriptor per selector wake (%.2f), sampled from:\n%s"
                .format(perEcho, wakesPerEcho, whereFrom),
        )
    }

    /**
     * A native echo whose socket's descriptor is above 127. [withDescriptorsAbove127] fills every free number below its
     * own when it opens, but a descriptor another thread closes afterwards (an earlier test's socket released late)
     * frees a low number again, and the echo takes it (112 on a JDK 17 lane). An echo that lands low is started toward
     * a discard address and stopped, so its loop releases its socket, once a fresh echo holds a number above 127.
     */
    private fun nativeEchoAbove127(): LinkEcho {
        val low = ArrayList<LinkEcho>()
        var echo = LinkEcho(LOOP_NAME, EchoStack.Native)
        while (echo.descriptor <= 127) {
            System.err.println("LoopAllocationTests: the echo socket took freed descriptor ${echo.descriptor}; opening another")
            low += echo
            assertTrue(low.size < LOW_DESCRIPTOR_RETRIES, "the echo socket took a descriptor at or below 127 $LOW_DESCRIPTOR_RETRIES times")
            echo = LinkEcho(LOOP_NAME, EchoStack.Native)
        }
        low.forEach { spare ->
            spare.start(InetSocketAddress("127.0.0.1", DISCARD_PORT))
            val stopped = CompletableFuture<Unit>()
            spare.loop.close { stopped.complete(Unit) }
            stopped.get(5, TimeUnit.SECONDS)
            spare.thread.join(5_000)
        }
        return echo
    }

    /** [socket], a JDK channel of this test's, is listed so that a failure writes its buffers and the kernel's UDP counters. */
    private fun listedForFailures(
        socket: DatagramChannel,
        role: QuicRole,
    ) = listForFailures(
        SocketReport(Granted.NotReported, (socket.localAddress as InetSocketAddress).port),
        role,
    )

    /** Stops [loop] and reads what it counted, on its own thread once it stopped. */
    private fun closedCounts(loop: Loop): LoopTally {
        val counts = CompletableFuture<LoopTally>()
        loop.close { counts.complete(loop.counts.tally()) }
        return counts.get(5, TimeUnit.SECONDS)
    }

    private fun LoopTally.line() = "loop received $datagramsIn, sent $datagramsOut, refused $sendRefusals sends, $receiveFailures receives"

    private companion object {
        const val LOOP_NAME = "core-loop-alloc"
        const val HELD_NAME = "core-loop-held"
        const val HELD_WINDOW = 2_000
        val HOLD = 3.milliseconds
        const val LOW_DESCRIPTOR_RETRIES = 16
        const val DISCARD_PORT = 9
        const val BOXED_INTEGER_BYTES = 16
        const val BOXED_KEY = "java.lang.Integer @ Integer.valueOf"
        const val SELECTOR_FRAME = "SelectorImpl.process"
        const val WARM_UP = 20_000
        const val WINDOW = 1_000
        const val WINDOWS = 20
        const val MEASURED = WINDOW * WINDOWS

        /** Measured windows that may be discarded for a resend before the gate gives up on the host's loopback. */
        const val MAX_DISCARDED = 20
    }
}
