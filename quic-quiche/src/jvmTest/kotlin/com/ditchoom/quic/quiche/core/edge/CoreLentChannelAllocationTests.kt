@file:OptIn(ExperimentalDatagramApi::class, InternalDatagramLoopApi::class)

package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.address.BindTo
import com.ditchoom.address.Host
import com.ditchoom.address.IpAddress
import com.ditchoom.address.LocalPort
import com.ditchoom.buffer.freeIfNeeded
import com.ditchoom.buffer.pool.BufferPool
import com.ditchoom.io.Deadline
import com.ditchoom.quic.DatagramSupport
import com.ditchoom.quic.QuicError
import com.ditchoom.quic.forServer
import com.ditchoom.quic.quiche.core.conn.MismatchResponse
import com.ditchoom.quic.quiche.core.loop.LoopSet
import com.ditchoom.quic.quiche.core.ready.NetStack
import com.ditchoom.quic.quiche.core.testing.ALLOCATION_SAMPLE
import com.ditchoom.quic.quiche.core.testing.DatagramEchoes
import com.ditchoom.quic.quiche.core.testing.PerfGates
import com.ditchoom.quic.quiche.core.testing.RealClock
import com.ditchoom.quic.quiche.core.testing.RealTime
import com.ditchoom.quic.quiche.core.testing.allocationSamples
import com.ditchoom.quic.quiche.core.testing.cleanWindow
import com.ditchoom.quic.quiche.core.testing.platformQuicheApi
import com.ditchoom.quic.quiche.core.testing.testNetStack
import com.ditchoom.quic.quiche.core.testing.withDescriptorsAbove127
import com.ditchoom.quic.session.QuicSessionStore
import com.ditchoom.testkit.flight.recordedBlocking
import com.ditchoom.testkit.udp.CopiedReceive
import com.ditchoom.testkit.udp.receiveCopied
import com.ditchoom.testshared.AllocationWindows
import com.ditchoom.testsuite.quic.skipOnMissingNativeLib
import com.ditchoom.transport.ExperimentalDatagramApi
import com.ditchoom.udp.InternalDatagramLoopApi
import com.ditchoom.udp.UdpSocket
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.coroutineScope
import java.nio.file.Files
import java.time.Instant
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import kotlin.coroutines.Continuation
import kotlin.coroutines.startCoroutine
import kotlin.test.Test
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

private val realClock = RealClock(RealTime.Cost)

/**
 * What a core client on a lent channel allocates per 64-byte datagram echo against a core server, on its loop thread,
 * with the JVM's per-thread allocation counter after warm-up: held to the gate of the same echo on a socket the core
 * owns ([CoreDatagramAllocationTests]). Each datagram crosses the lent channel's io both ways, so a per-datagram object
 * on its loop side, the copy into the loop's receive buffer and the copy into a send slot, shows here. The lent io's
 * coroutines run on [com.ditchoom.io.ownPumps], beside the channel's own code (the demultiplexer, NIO):
 * what those threads allocate is printed, and what the lent io's own code allocates there, read from JFR allocation
 * samples whose innermost frame is ours, is gated.
 */
class CoreLentChannelAllocationTests {
    @Test
    fun aDatagramEchoOnALentChannelAllocatesNoMoreOnTheLoopThanOnAnOwnedSocket() =
        recordedBlocking {
            withDescriptorsAbove127 {
                skipOnMissingNativeLib(CoreLentChannelAllocationTests::class) {
                    val on = coreTestOptions.withDatagrams(DatagramSupport.Enabled()).withSessionStore(QuicSessionStore.NotKept)
                    withCoreServer(realClock, options = on.forServer(), onConnection = { echoDatagrams(it.datagramChannel()) }) { server ->
                        coroutineScope {
                            // The demultiplexer reads on the default dispatcher: this test's own thread blocks while it measures.
                            val demux = CoroutineScope(coroutineContext + Dispatchers.Default)
                            val shared =
                                UdpSocket
                                    .bind(
                                        BindTo.at(IpAddress(LOOPBACK), LocalPort.Ephemeral),
                                        bufferFactory = BufferPool.io,
                                    ).shareQuic(demux)
                            val loops = LoopSet(1, clock = realClock, stack = testNetStack)
                            try {
                                val client =
                                    coreConnect(
                                        mismatch = MismatchResponse.Fail,
                                        host = Host(LOOPBACK),
                                        port = server.port,
                                        identity = Host("localhost"),
                                        options = on,
                                        factory = BufferPool.io,
                                        api = platformQuicheApi(),
                                        deadline = ConnectDeadline.after(10.seconds, realClock.clocks),
                                        readPolicy = Deadline.Within(10.seconds),
                                        writePolicy = Deadline.Within(10.seconds),
                                        loops = loops,
                                        ride = ClientRide.Lent(lentChannelOf(shared.quic)),
                                    )
                                gate(client)
                                client.connection.close(QuicError.NoError)
                            } finally {
                                loops.close()
                                shared.close()
                            }
                        }
                    }
                }
            }
        }

    private fun gate(client: CoreClient) {
        val dispatcher = ArrayQueueDispatcher(CALLER_THREAD)
        val done = CompletableFuture<kotlin.Result<Pair<Double, Double>>>()
        suspend { measure(client, client.connection.datagramChannel()) }
            .startCoroutine(Continuation(dispatcher + Job()) { done.complete(it) })
        val (loop, io) = done.get(TIMEOUT_SECONDS, TimeUnit.SECONDS).getOrThrow()
        dispatcher.close()
        println(
            "[core lent-channel allocation] loop %.1f B/echo, lent io and channel %.1f B/echo; their sites:\n%s".format(loop, io, ioSites),
        )
        val loopGate =
            when (testNetStack) {
                is NetStack.Native -> LOOP_GATE
                is NetStack.Jdk -> JDK_LOOP_GATE
            }
        PerfGates.record(
            CoreLentChannelAllocationTests::class.java,
            "lent-datagram-echo",
            "loop-bytes",
            loop,
            loopGate.toDouble(),
            "B-per-echo",
        )
        assertTrue(
            loop <= loopGate,
            "loop thread on a lent channel: %.1f B/datagram echo (gate %d); sites:\n%s".format(loop, loopGate, sites),
        )
        PerfGates.record(CoreLentChannelAllocationTests::class.java, "lent-datagram-echo", "own-io-bytes", ownIo, IO_GATE, "B-per-echo")
        assertTrue(
            ownIo <= IO_GATE,
            "the lent io's own code on its threads: %.1f B/datagram echo (gate %.0f); sites:\n%s".format(ownIo, IO_GATE, ownIoSites),
        )
    }

    /** On the caller's thread: warms up, then counts what the client's loop, and the threads of the lent io, allocate per echo. */
    private suspend fun measure(
        client: CoreClient,
        channel: CoreDatagramChannel,
    ): Pair<Double, Double> {
        DatagramEchoes(channel, PAYLOAD).use { echoes ->
            repeat(WARM_UP) { echoes.echo() }
            val loopId = threadId(client.loop.name)
            val ioIds = defaultWorkers()
            val measured =
                cleanWindow(listOf(echoes)) {
                    val recording = jdk.jfr.Recording()
                    recording.enable(ALLOCATION_SAMPLE).with("throttle", "off").withStackTrace()
                    recording.start()
                    val from = Instant.now()
                    val rounds =
                        AllocationWindows.roundsOn(longArrayOf(loopId) + ioIds, ROUNDS) { repeat(MEASURED / ROUNDS) { echoes.echo() } }
                    val loop = rounds.smallest(0).toDouble() / (MEASURED / ROUNDS)
                    // The workers' summed bytes of the round that held the least of them.
                    val io = (0 until ROUNDS).minOf { r -> ioIds.indices.sumOf { rounds.all(it + 1)[r] } }.toDouble() / (MEASURED / ROUNDS)
                    recording.stop()
                    val dump = Files.createTempFile("core-lent-loop", ".jfr")
                    recording.dump(dump)
                    recording.close()
                    sites = sitesOf(sampled(dump, from) { it == client.loop.name })
                    val onIo = sampled(dump, from) { it.startsWith(DEFAULT_WORKER) }
                    Files.delete(dump)
                    ioSites = sitesOf(onIo)
                    ownIo = onIo.filter { ours(it.top) }.sumOf { it.weight }.toDouble() / MEASURED
                    ownIoSites = sitesOf(onIo.filter { ours(it.top) })
                    loop to io
                }
            println("[core lent-channel allocation] $echoes; ${measured.discarded} measured windows discarded")
            return measured.value
        }
    }

    /** The loop's allocation sites over the measured echoes, in bytes per echo: what a failed gate prints. */
    private var sites = ""

    /** The same for the threads the lent io's coroutines and the channel's own code run on: printed. */
    private var ioSites = ""

    /** What the lent io's own code allocated on those threads, per echo: sampled, so read as an upper bound. */
    private var ownIo = 0.0
    private var ownIoSites = ""

    /** One allocation sample: where, the class of its innermost frame, and the bytes it stands for. */
    private class Sampled(
        val site: String,
        val top: String,
        val weight: Long,
    )

    private fun sampled(
        dump: java.nio.file.Path,
        from: Instant,
        onThread: (String) -> Boolean,
    ): List<Sampled> =
        allocationSamples(dump, onThread)
            .filter { it.startTime >= from }
            .map { e ->
                val frames = e.stackTrace?.frames.orEmpty()
                val site = frames.take(6).joinToString(" < ") { "${it.method.type.name.substringAfterLast('.')}.${it.method.name}" }
                Sampled(
                    "${e.getClass("objectClass").name} @ $site",
                    frames
                        .firstOrNull()
                        ?.method
                        ?.type
                        ?.name
                        .orEmpty(),
                    e.getLong("weight"),
                )
            }

    private fun sitesOf(samples: List<Sampled>): String {
        val bySite = HashMap<String, Long>()
        for (s in samples) bySite.merge(s.site, s.weight, Long::plus)
        return bySite.entries
            .sortedByDescending { it.value }
            .take(10)
            .joinToString("\n") { "  ${it.value / MEASURED} B/echo ${it.key}" }
    }

    /** Whether an allocation's innermost frame is the lent io's own code, not the channel's or the coroutine library's. */
    private fun ours(frameClass: String): Boolean = OWN_CLASSES.any { frameClass.startsWith(it) }

    private suspend fun echoDatagrams(channel: CoreDatagramChannel) {
        while (true) {
            when (val result = channel.receiveCopied()) {
                is CopiedReceive.Received -> {
                    val payload = result.datagram.payload
                    channel.send(payload)
                    payload.freeIfNeeded()
                }
                is CopiedReceive.Closed -> return
            }
        }
    }

    private fun threadId(name: String): Long =
        Thread
            .getAllStackTraces()
            .keys
            .first { it.name == name }
            .id

    /** The default dispatcher's workers, where the lent io's receiver and sender run, with the channel's own code. */
    private fun defaultWorkers(): LongArray =
        Thread
            .getAllStackTraces()
            .keys
            .filter { it.name.startsWith(DEFAULT_WORKER) }
            .map { it.id }
            .toLongArray()

    private companion object {
        const val LOOPBACK = "127.0.0.1"
        const val CALLER_THREAD = "core-lent-alloc-caller"
        const val DEFAULT_WORKER = "DefaultDispatcher-worker"

        /** The lent io's own code, by class name prefix: what [IO_GATE] holds. */
        val OWN_CLASSES =
            listOf(
                "com.ditchoom.quic.quiche.core.edge.Lent",
                "com.ditchoom.quic.quiche.core.edge.ReplyAddresses",
                "com.ditchoom.quic.quiche.core.edge.WaiterCell",
                "com.ditchoom.quic.quiche.core.edge.OpGuard",
                "com.ditchoom.quic.quiche.core.udp.LentDrops",
            )

        /** The lent io's own objects on its threads, per echo: none, with room for one sample's weight spread over the run. */
        const val IO_GATE = 8.0

        /** The owned-socket echo's gates ([CoreDatagramAllocationTests]): a lent channel adds nothing on the loop. */
        const val LOOP_GATE = 8
        const val JDK_LOOP_GATE = 130
        const val PAYLOAD = 64
        const val WARM_UP = 5_000
        const val MEASURED = 20_000
        const val ROUNDS = 4
        const val TIMEOUT_SECONDS = 120L
    }
}
