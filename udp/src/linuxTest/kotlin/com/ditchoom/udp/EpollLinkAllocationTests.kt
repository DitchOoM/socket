@file:OptIn(
    InternalIoApi::class,
    InternalDatagramLoopApi::class,
    InternalSocketApi::class,
    ExperimentalForeignApi::class,
    NativeRuntimeApi::class,
    ExperimentalStdlibApi::class,
    com.ditchoom.sansio.ExperimentalSansIoApi::class,
)

package com.ditchoom.udp

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.deterministic
import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.datagram.PeerKey
import com.ditchoom.io.datagram.ReceiveResult
import com.ditchoom.io.datagram.SendMark
import com.ditchoom.io.datagram.SendOptions
import com.ditchoom.io.datagram.SendResult
import com.ditchoom.io.datagram.receive
import com.ditchoom.sansio.Put
import com.ditchoom.transport.InternalSocketApi
import com.ditchoom.transport.datagram.close
import kotlinx.cinterop.ExperimentalForeignApi
import kotlin.native.runtime.GC
import kotlin.native.runtime.NativeRuntimeApi
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertTrue
import kotlin.time.Duration

/**
 * A datagram sent and received on the epoll link makes no object: not its record, not its sender's key (the table finds the one made
 * the first time), not its result (one per count, made once). Counted as the objects the collector sweeps and keeps over [OPS]
 * datagrams, the fewest of several windows, so a debug test binary is as good as the release one; the few that remain are the harness's.
 */
internal class EpollLinkAllocationTests {
    private val rigs = ArrayList<LinkRig>()
    private val payloads = ArrayList<PlatformBuffer>()

    @AfterTest
    fun closeAll() {
        rigs.forEach { it.close() }
        payloads.forEach { it.freeNativeMemory() }
    }

    private fun pair(batching: UdpBatching): Pair<LinkRig, LinkRig> {
        val engine = PosixDatagramEngine(BufferFactory.deterministic())

        fun open() = LinkRig(openOn(engine, specOf(loopback4(), batching = batching)), slots = 32, slotBytes = 1500).also { rigs += it }
        return open() to open()
    }

    private fun payload(size: Int): PlatformBuffer =
        BufferFactory.deterministic().allocate(size.bytes).also {
            repeat(size) { i -> it.writeByte(i.toByte()) }
            it.resetForRead()
            payloads += it
        }

    /** One pass: [datagrams] sent from [a] to [b] (marked, so the ECN path is in it) and all received and released. */
    private fun pass(
        a: LinkRig,
        b: LinkRig,
        body: PlatformBuffer,
        datagrams: Int,
    ) {
        for (i in 0 until datagrams) {
            body.position(0)
            // check, not assertEquals: the assertion helpers make a message object on every call, which is the harness's and not the link's.
            check(a.outbox.put(b.local, PeerKey.Unknown, body, SendOptions.Plain.mark(SendMark.Ect0)) == Put.Taken)
        }
        // The socket may take fewer than were queued (its send buffer holds only so many until the receiver has read): what it did
        // not take stays queued, and the next turn of this loop sends it, as the link's contract says. Nothing here waits on a clock.
        var received = 0
        while (received < datagrams) {
            if (a.outbox.count > 0) {
                val sent = a.link.send(a.outbox)
                check(sent is SendResult.Took)
                a.outbox.consume(sent.count)
            }
            when (val result = b.link.receive(b.inbox)) {
                is ReceiveResult.Got -> received += result.count
                is ReceiveResult.Backlog -> received += result.count
                ReceiveResult.Empty -> if (a.outbox.count == 0) b.awaitReadable()
                is ReceiveResult.Refused -> check(false) { "refused ${result.refusal}" }
                is ReceiveResult.PeerRefused -> Unit // a hint about one peer: read on
            }
            b.inbox.release()
        }
    }

    /** What the pass without the link makes: the datagrams written into the outbox and consumed again. */
    private fun staging(
        a: LinkRig,
        b: LinkRig,
        body: PlatformBuffer,
        datagrams: Int,
    ) {
        for (i in 0 until datagrams) {
            body.position(0)
            a.outbox.put(b.local, PeerKey.Unknown, body, SendOptions.Plain.mark(SendMark.Ect0))
        }
        a.outbox.consume(datagrams)
    }

    private fun check(
        batching: UdpBatching,
        datagrams: Int,
    ) {
        val (a, b) = pair(batching)
        val body = payload(1200)
        // The first passes make what is made once: records, the sender's key, the result objects.
        repeat(8) { pass(a, b, body, datagrams) }
        val staged = fewestObjects { staging(a, b, body, datagrams) }
        // Receiving what the sends above did not leave: the sends fill the socket, so a window of them alone drains first.
        val full = fewestObjects { pass(a, b, body, datagrams) }
        val made = full - staged
        println(
            "[epoll link allocation] $batching, $datagrams per pass: staging $staged, send+receive passes $full objects over $OPS passes",
        )
        assertTrue(made <= SLACK, "$OPS passes of $datagrams made $made objects over staging ($full against $staged) on $batching")
    }

    @Test
    fun aDatagramOnAnEpollLinkWithOneDatagramPerCallMakesNoObject() = check(UdpBatching.OneDatagramPerCall, datagrams = 1)

    @Test
    fun aDatagramOnAnEpollLinkWithSeveralPerCallMakesNoObject() = check(UdpBatching.WithoutSegments, datagrams = 16)

    @Test
    fun aDatagramOnAnEpollLinkWithSegmentsAndCoalescingMakesNoObject() = check(UdpBatching.Newest, datagrams = 16)

    /** The fewest objects the collector found made over [ROUNDS] windows of [OPS] datagrams (passes of whatever size). */
    private fun fewestObjects(pass: () -> Unit): Long {
        val interval = GC.regularGCInterval
        val least = GC.minHeapBytes
        try {
            GC.regularGCInterval = Duration.INFINITE
            GC.minHeapBytes = HELD_OFF
            GC.collect()
            var fewest = Long.MAX_VALUE
            var windows = 0
            while (windows < ROUNDS) {
                GC.collect()
                val start = checkNotNull(GC.lastGCInfo)
                var done = 0
                while (done < OPS) {
                    pass()
                    done += PASS_SIZE_HINT
                }
                GC.collect()
                val end = checkNotNull(GC.lastGCInfo)
                if (end.epoch != start.epoch + 1) continue
                windows++
                val found = end.sweepStatistics.values.sumOf { it.sweptCount + it.keptCount }
                val kept = start.sweepStatistics.values.sumOf { it.keptCount }
                fewest = minOf(fewest, found - kept)
            }
            return fewest
        } finally {
            GC.minHeapBytes = least
            GC.regularGCInterval = interval
        }
    }

    private companion object {
        const val OPS = 1_024
        const val ROUNDS = 5
        const val HELD_OFF = 2L shl 30

        /** Passes counted per window by the pass size the checks use: one per window datagram for 1, sixteen per sixteen. */
        const val PASS_SIZE_HINT = 1

        /** The few objects a window of the harness itself makes (the collector's own bookkeeping), not per datagram. */
        const val SLACK = 16L
    }
}
