@file:OptIn(com.ditchoom.io.InternalIoApi::class, com.ditchoom.tcp.natives.InternalTcpNatApi::class)

package com.ditchoom.tcp.internal.seat

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.bytes
import com.ditchoom.io.loop.ChannelLoop
import com.ditchoom.tcp.NoLimitReason
import com.ditchoom.tcp.natives.TcpNatHost
import com.ditchoom.tcp.natives.TcpNatLibrary
import com.ditchoom.tcp.natives.TcpNatLoadRefusal
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import java.net.InetSocketAddress
import java.nio.ByteBuffer
import java.nio.channels.ServerSocketChannel
import java.nio.channels.SocketChannel
import java.util.concurrent.atomic.AtomicLong
import kotlin.concurrent.thread
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * The unsent limit against a real kernel, on loopback: what the kernel holds unsent for a connection whose peer stopped reading
 * stays within the limit and one write, a peer that reads fast is never held back, and nothing here depends on how fast the
 * machine is: each assertion compares counts the kernel reports with limits the rule reports.
 */
class UnsentLimitSocketTest {
    private class Rig(
        limited: Boolean,
    ) : AutoCloseable {
        init {
            assumeNativesBuiltForThisHost()
        }

        val listener: ServerSocketChannel = ServerSocketChannel.open().bind(InetSocketAddress("127.0.0.1", 0))
        val client: SocketChannel = SocketChannel.open(listener.localAddress)
        val peer: SocketChannel = listener.accept()
        val loop = ChannelLoop("unsent-limit-test").also { it.start() }
        val limit: UnsentLimit
        val seat: TcpSeat
        val nat = TcpNatLibrary.open()
        val fd: Int

        init {
            client.configureBlocking(false)
            fd = nat.fdOf(client)
            val opened = openUnsentSocket(client)
            limit =
                if (limited) {
                    val ready = assertIs<UnsentOpened.Ready>(opened, "the natives of this host are on the test classpath")
                    if (ready.counted) {
                        UnsentLimit.Counted(
                            UnsentRule(),
                            ready.socket,
                        )
                    } else {
                        UnsentLimit.KernelKept(UnsentRule(), ready.socket)
                    }
                } else {
                    UnsentLimit.PlatformKept(NoLimitReason.UnsupportedHost("the control: no limit"))
                }
            seat = TcpSeat(client, loop, limit) { error("no reads here") }
        }

        fun unsent(): Long = nat.unsent(fd)

        override fun close() {
            seat.close()
            client.close()
            peer.close()
            listener.close()
        }
    }

    private val chunk = 64 * 1024

    @Test
    fun aHostTheLibraryIsNotBuiltForAnswersWithTheTypedReasons() {
        val host = runCatching { TcpNatHost.ofThisJvm() }
        val rig = ServerSocketChannel.open().bind(InetSocketAddress("127.0.0.1", 0))
        rig.use { listener ->
            SocketChannel.open(listener.localAddress).use { client ->
                client.configureBlocking(false)
                val opened = openUnsentSocket(client)
                if (host.isSuccess) {
                    // A built host: the loader names a host, and the TCP side did not refuse it as unsupported.
                    assertTrue(host.getOrThrow().resource.isNotEmpty())
                    assertTrue(
                        opened !is UnsentOpened.Refused || opened.why !is NoLimitReason.UnsupportedHost,
                        "a host tcpnat is built for is never refused as unsupported: $opened",
                    )
                } else {
                    val refusal = assertIs<TcpNatLoadRefusal.NoLibraryForHost>(host.exceptionOrNull())
                    assertFailsWith<TcpNatLoadRefusal.NoLibraryForHost> { TcpNatLibrary.open() }
                    assertEquals(System.getProperty("os.name"), refusal.osName)
                    val refused = assertIs<UnsentOpened.Refused>(opened, "no library for this host: no limit")
                    assertIs<NoLimitReason.UnsupportedHost>(refused.why)
                }
            }
        }
    }

    /** Writes [chunk]-byte buffers until [total] bytes were accepted, counting each accepted one in [accepted]. */
    private fun kotlinx.coroutines.CoroutineScope.writer(
        rig: Rig,
        total: Long,
        accepted: AtomicLong,
    ) = async(Dispatchers.IO) {
        val buffer = BufferFactory.Default.allocate(chunk.bytes)
        try {
            while (accepted.get() < total) {
                buffer.position(0)
                buffer.setLimit(chunk)
                rig.seat.writer.write(buffer)
                accepted.addAndGet(chunk.toLong())
            }
            null
        } catch (e: Throwable) {
            // The write that ended is the answer, not a failure of the test's own scope.
            e
        }
    }

    /** Waits until [accepted] stood still for [still] polls: the writer is parked on the kernel or the limit. */
    private suspend fun awaitStall(
        accepted: AtomicLong,
        still: Int = 15,
    ) {
        var last = -1L
        var steady = 0
        withTimeout(60_000) {
            while (steady < still) {
                delay(100)
                val now = accepted.get()
                steady = if (now == last) steady + 1 else 0
                last = now
            }
        }
    }

    private fun drain(
        peer: SocketChannel,
        total: AtomicLong,
    ): Thread =
        thread(isDaemon = true, name = "unsent-limit-drain") {
            val sink = ByteBuffer.allocateDirect(1 shl 18)
            try {
                while (true) {
                    val n = peer.read(sink.clear())
                    if (n < 0) break
                    total.addAndGet(n.toLong())
                }
            } catch (_: Exception) {
            }
        }

    @Test
    fun aStalledReaderLeavesNoMoreUnsentInTheKernelThanTheLimitAndOneWrite() =
        runBlocking<Unit> {
            Rig(limited = true).use { rig ->
                val accepted = AtomicLong()
                val writing = writer(rig, total = 1L shl 30, accepted = accepted)
                awaitStall(accepted)
                val unsent = rig.unsent()
                println("EVIDENCE limited: kernel unsent $unsent B, limit ${rig.limit.limit} B, writer stalled after ${accepted.get()} B")
                assertTrue(unsent >= 0, "the kernel answered: $unsent")
                assertTrue(
                    unsent <= rig.limit.limit + chunk,
                    "kernel unsent $unsent against the limit ${rig.limit.limit} and one write of $chunk",
                )
                assertTrue(rig.limit.limit in UnsentRule.FLOOR..UnsentRule.CEILING)
                writing.cancel()
            }
        }

    @Test
    fun theControl_withNoLimitAStalledReaderLeavesFarMoreUnsentThanTheFloor() =
        runBlocking<Unit> {
            Rig(limited = false).use { rig ->
                val accepted = AtomicLong()
                val writing = writer(rig, total = 1L shl 30, accepted = accepted)
                awaitStall(accepted)
                val unsent = rig.unsent()
                println("EVIDENCE control (no limit): kernel unsent $unsent B, writer stalled after ${accepted.get()} B")
                assertTrue(unsent > UnsentRule.FLOOR + chunk, "without a limit the kernel holds more than the floor and a write: $unsent")
                writing.cancel()
            }
        }

    /** Waits until [read] answers the same as often as nothing more can be on its way, and answers it. */
    private suspend fun settled(read: suspend () -> Long): Long =
        withTimeout(60_000) {
            var last = read()
            var steady = 0
            while (steady < 15) {
                delay(100)
                val now = read()
                steady = if (now == last) steady + 1 else 0
                last = now
            }
            last
        }

    private suspend fun changedFrom(
        before: Long,
        read: suspend () -> Long,
    ): Long =
        withTimeout(60_000) {
            var now = read()
            while (now == before) {
                delay(10)
                now = read()
            }
            now
        }

    @Test
    fun whatThePeerTakesOfOneWriteThatWaitsIsSeen_withALimitAndWithout() =
        runBlocking<Unit> {
            for (limited in listOf(true, false)) {
                Rig(limited).use { rig ->
                    val whole = BufferFactory.Default.allocate((64 * 1024 * 1024).bytes)
                    whole.position(0)
                    whole.setLimit(64 * 1024 * 1024)
                    val writing =
                        async(Dispatchers.IO) {
                            try {
                                rig.seat.writer.write(whole)
                                null
                            } catch (e: Exception) {
                                e // The rig closes under it.
                            }
                        }
                    var before = settled(rig.seat::sentOut)
                    // It comes to rest: a peer that takes nothing is no progress. The peer's system may still take a little some seconds later, when
                    // it grows its buffer or answers a probe of its closed window, so what is asked is that it ends, not when.
                    withTimeout(60_000) {
                        while (true) {
                            val again = settled(rig.seat::sentOut)
                            if (again == before) break
                            before = again
                        }
                    }
                    val sink = ByteBuffer.allocateDirect(1 shl 20)
                    repeat(4) {
                        var taken = 0
                        while (taken < 1 shl 20) taken += rig.peer.read(sink.clear())
                        val now = changedFrom(before, rig.seat::sentOut)
                        assertTrue(now > before, "limited=$limited: $now after $before")
                        before = settled(rig.seat::sentOut)
                    }
                    assertTrue(writing.isActive, "limited=$limited: it is one write all the time")
                }
            }
        }

    @Test
    fun theParkedWriteWakesWithNoTimerWhenThePeerReadsAgain_andEveryByteArrives() =
        runBlocking<Unit> {
            Rig(limited = true).use { rig ->
                val accepted = AtomicLong()
                val total = 32L * 1024 * 1024
                val writing = writer(rig, total = total, accepted = accepted)
                awaitStall(accepted)
                assertTrue(accepted.get() < total, "the write was held by the limit: ${accepted.get()}")
                val arrived = AtomicLong()
                val reader = drain(rig.peer, arrived)
                withTimeout(60_000) { writing.await() }
                // Every accepted byte reaches the peer: the wake lost nothing.
                rig.seat.close()
                rig.client.close()
                reader.join(30_000)
                assertEquals(accepted.get(), arrived.get())
            }
        }

    @Test
    fun aFastReaderIsNeverHeldBack_everyByteArrivesAndTheLimitStaysInItsBounds() =
        runBlocking<Unit> {
            Rig(limited = true).use { rig ->
                val arrived = AtomicLong()
                val reader = drain(rig.peer, arrived)
                val accepted = AtomicLong()
                val total = 512L * 1024 * 1024
                withTimeout(120_000) { writer(rig, total = total, accepted = accepted).await() }
                rig.seat.close()
                rig.client.close()
                reader.join(60_000)
                assertEquals(accepted.get(), arrived.get())
                assertTrue(rig.limit.limit in UnsentRule.FLOOR..UnsentRule.CEILING)
                assertTrue(rig.limit.peakUnsent <= UnsentRule.CEILING + chunk, "peak ${rig.limit.peakUnsent}")
            }
        }

    /**
     * The fast reader's throughput with the limit and without it, interleaved rounds, printed as evidence and never asserted: how far a
     * real loop's lateness raises the limit, and how fast bytes move, depend on the machine, so only the delivery of every byte is
     * asserted. That the limit rises for a fast reader and a late loop is `UnsentLimitDrivenTest`, on a forced kernel and clock.
     */
    @Test
    fun aFastReaderMovesEveryByteWithTheLimit_throughputIsEvidenceNotAThreshold() =
        runBlocking<Unit> {
            val total = 256L * 1024 * 1024
            val limitedRates = ArrayList<Double>()
            val unlimitedRates = ArrayList<Double>()
            var grown = 0L
            repeat(5) {
                for (limited in listOf(true, false)) {
                    Rig(limited = limited).use { rig ->
                        val arrived = AtomicLong()
                        val reader = drain(rig.peer, arrived)
                        val accepted = AtomicLong()
                        val began = System.nanoTime()
                        withTimeout(120_000) { writer(rig, total = total, accepted = accepted).await() }
                        val seconds = (System.nanoTime() - began) / 1e9
                        rig.seat.close()
                        rig.client.close()
                        reader.join(60_000)
                        assertEquals(accepted.get(), arrived.get())
                        if (limited) {
                            limitedRates += accepted.get() / 1048576.0 / seconds
                            grown = maxOf(grown, rig.limit.limit)
                        } else {
                            unlimitedRates += accepted.get() / 1048576.0 / seconds
                        }
                    }
                }
            }

            fun summary(r: List<Double>) = "median %.0f MB/s, range %.0f-%.0f".format(r.sorted()[r.size / 2], r.min(), r.max())
            println("EVIDENCE fast reader, limited:   ${summary(limitedRates)}; the limit reached $grown B")
            println("EVIDENCE fast reader, unlimited: ${summary(unlimitedRates)}")
        }

    @Test
    fun closingTheSeatWhileAWriteIsParkedOnTheLimitFailsTheWriteAtOnce() =
        runBlocking<Unit> {
            Rig(limited = true).use { rig ->
                val accepted = AtomicLong()
                val writing = writer(rig, total = 1L shl 30, accepted = accepted)
                awaitStall(accepted)
                rig.seat.close()
                val failed = withTimeout(30_000) { writing.await() }
                assertNotNull(failed, "the parked write ended with the close's cause, not by finishing")
            }
        }

    @Test
    fun aLimitOnAClosedChannelAsksTheKernelNothing() {
        Rig(limited = true).use { rig ->
            val opened = assertIs<UnsentOpened.Ready>(openUnsentSocket(rig.client))
            assertTrue(opened.socket.setUnsentLowat(128 * 1024))
            rig.client.close()
            assertEquals(-1L, opened.socket.unsent())
            assertEquals(false, opened.socket.setUnsentLowat(1024))
            assertEquals(0L, opened.socket.roundTripNanos())
        }
    }

    @Test
    fun aRefusedOpeningIsTheCallerPlatformsOwnBehaviour() {
        val kept = UnsentLimit.PlatformKept(NoLimitReason.Node)
        assertEquals(1234L, kept.allow(1234L))
        assertEquals(0L, kept.limit)
    }
}
