package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.freeIfNeeded
import com.ditchoom.buffer.pool.BufferPool
import com.ditchoom.quic.DatagramOptions
import com.ditchoom.quic.DatagramQueueLength
import com.ditchoom.quic.DatagramSupport
import com.ditchoom.quic.QuicError
import com.ditchoom.quic.forServer
import com.ditchoom.quic.quiche.core.loop.LoopSet
import com.ditchoom.quic.quiche.core.ready.NetStack
import com.ditchoom.quic.quiche.core.testing.CrossingCount
import com.ditchoom.quic.quiche.core.testing.RealClock
import com.ditchoom.quic.quiche.core.testing.RealTime
import com.ditchoom.quic.quiche.core.testing.allocationSamples
import com.ditchoom.quic.quiche.core.testing.platformQuicheApi
import com.ditchoom.quic.quiche.core.testing.testNetStack
import com.ditchoom.quic.quiche.core.testing.withDescriptorsAbove127
import com.ditchoom.testkit.flight.recordedBlocking
import com.ditchoom.testshared.AllocationWindows
import com.ditchoom.testsuite.quic.skipOnMissingNativeLib
import java.time.Instant
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertTrue
import kotlin.test.fail

private val realClock = RealClock(RealTime.LoopbackSocket)

/**
 * A sender that keeps the core's datagram send queue backed up, over loopback, waiting for room each time it is told
 * the queue is full: what the client's loop allocates per datagram, and how many calls into quiche's `dgram_send` it
 * makes beyond one per datagram quiche took: the refusals that find quiche's hand-off full, one per round that fills it.
 */
class CoreDatagramFlowTests {
    private val loops = LoopSet(1, clock = realClock, stack = testNetStack)

    @AfterTest
    fun closeLoops() = loops.close()

    @Test
    fun aBackedUpDatagramFlowAllocatesNothingOnTheLoop() =
        flow(platformQuicheApi()) { client, channel, payload ->
            val loop =
                Thread
                    .getAllStackTraces()
                    .keys
                    .first { it.name == client.loop.name }
                    .id
            val recording = jdk.jfr.Recording()
            recording.enable("jdk.ObjectAllocationSample").with("throttle", "off").withStackTrace()
            recording.start()
            val from = Instant.now()
            var accepted = 0L
            val rounds = AllocationWindows.roundsOn(longArrayOf(loop), ROUNDS) { accepted += send(channel, payload, MEASURED / ROUNDS) }
            val perDatagram = rounds.smallest(0).toDouble() / (accepted / ROUNDS)
            recording.stop()
            println("[core datagram flow] loop %.2f B/datagram over %d datagrams".format(perDatagram, accepted))
            val gate =
                when (testNetStack) {
                    is NetStack.Native -> LOOP_GATE
                    is NetStack.Jdk -> JDK_LOOP_GATE
                }
            if (perDatagram > gate) {
                fail(
                    "loop: %.2f B/datagram (gate %d), where:\n%s".format(
                        perDatagram,
                        gate,
                        where(recording, from, client.loop.name, MEASURED),
                    ),
                )
            }
        }

    @Test
    fun aBackedUpDatagramFlowRefusesOncePerFullHandOffAndOncePerTurnAtMost() {
        val count = CrossingCount(platformQuicheApi())
        flow(count.api) { _, channel, payload ->
            count.start()
            val accepted = send(channel, payload, MEASURED)
            count.stop()
            val calls = count.byFunction().toMap()
            val sends = calls["connDgramSend"] ?: 0L
            val turns = calls["connReadable"] ?: 0L
            val refusals = sends - accepted
            println(
                "[core datagram flow] %d datagrams, %d turns: %d dgram_send, %.2f refused per turn"
                    .format(accepted, turns, sends, refusals.toDouble() / turns),
            )
            // One refusal ends each round that fills quiche's hand-off: a turn writes several, and starts at most one more.
            val bound = turns + accepted / HAND_OFF + SLACK
            assertTrue(refusals <= bound, "dgram_send refused $refusals times in $turns turns, over the bound $bound")
        }
    }

    /** A client on [api] whose sender keeps the queue backed up, warmed up, against a server that receives everything. */
    private fun flow(
        api: com.ditchoom.quic.quiche.QuicheApi,
        measure: suspend (CoreClient, CoreDatagramChannel, PlatformBuffer) -> Unit,
    ) = recordedBlocking {
        withDescriptorsAbove127 {
            skipOnMissingNativeLib(CoreDatagramFlowTests::class) {
                val options =
                    coreTestOptions.withDatagrams(
                        DatagramSupport.Enabled(
                            DatagramOptions.Default.withSendQueueLen((DatagramQueueLength.of(DEPTH) as DatagramQueueLength.Made.Ok).length),
                        ),
                    )
                withCoreServer(realClock, options = options.forServer(), onConnection = { drain(it) }) { server ->
                    val client = connectCore(realClock, server.port, loops = loops, api = api, options = options)
                    val channel = client.connection.coreDatagrams
                    val payload =
                        BufferPool.io.allocate(PAYLOAD.bytes).apply {
                            repeat(PAYLOAD) { writeByte(it.toByte()) }
                            resetForRead()
                        }
                    send(channel, payload, WARM_UP)
                    measure(client, channel, payload)
                    payload.freeIfNeeded()
                    client.connection.close(QuicError.NoError)
                }
            }
        }
    }

    /** Sends [count] datagrams, waiting for room whenever the queue is full; returns how many were queued. */
    private suspend fun send(
        channel: CoreDatagramChannel,
        payload: PlatformBuffer,
        count: Int,
    ): Long {
        var queued = 0L
        while (queued < count) {
            when (val sent = channel.offer(payload)) {
                is DatagramAnswer.Queued -> queued++
                is DatagramAnswer.QueueFull -> sent.awaitRoom()
                is DatagramAnswer.TooLarge, is DatagramAnswer.NotQueued -> error("unexpected: $sent")
            }
        }
        return queued
    }

    /** The loop's allocation sites the recording sampled since [from], heaviest first, per datagram of [count]. */
    private fun where(
        recording: jdk.jfr.Recording,
        from: Instant,
        loop: String,
        count: Int,
    ): String {
        val dump =
            java.nio.file.Files
                .createTempFile("core-datagram-flow", ".jfr")
        recording.dump(dump)
        val sites = HashMap<String, Long>()
        allocationSamples(dump) { it == loop }
            .filter { it.startTime >= from }
            .forEach { e ->
                val frames =
                    e.stackTrace
                        ?.frames
                        .orEmpty()
                        .take(FRAMES)
                        .joinToString(" < ") { "${it.method.type.name.substringAfterLast('.')}.${it.method.name}" }
                sites.merge("${e.getClass("objectClass").name} @ $frames", e.getLong("weight"), Long::plus)
            }
        java.nio.file.Files
            .delete(dump)
        return sites.entries
            .sortedByDescending { it.value }
            .take(SITES)
            .joinToString("\n") { "  %.1f B/datagram %s".format(it.value.toDouble() / count, it.key) }
    }

    private suspend fun drain(connection: CoreConnection) {
        while (true) {
            when (val got = connection.coreDatagrams.receiveDatagram()) {
                is SingleDatagramReceive.Received -> got.buffer.freeIfNeeded()
                is SingleDatagramReceive.Closed, SingleDatagramReceive.Overlapped -> return
            }
        }
    }

    private companion object {
        const val DEPTH = 128
        const val PAYLOAD = 64
        const val WARM_UP = 20_000
        const val MEASURED = 100_000
        const val ROUNDS = 4
        const val LOOP_GATE = 8
        const val JDK_LOOP_GATE = 130

        /** quiche's hand-off at this depth: the 32 that fill a packet with small datagrams. */
        const val HAND_OFF = 32
        const val SLACK = 64L
        const val FRAMES = 8
        const val SITES = 12
    }
}
