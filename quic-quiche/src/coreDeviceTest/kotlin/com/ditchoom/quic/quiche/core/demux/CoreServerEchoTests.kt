@file:OptIn(InternalIoApi::class)

package com.ditchoom.quic.quiche.core.demux

import com.ditchoom.io.Clocks
import com.ditchoom.io.InternalIoApi
import com.ditchoom.quic.QuicError
import com.ditchoom.quic.quiche.Ipv4Half
import com.ditchoom.quic.quiche.core.edge.connectCore
import com.ditchoom.quic.quiche.core.edge.echoOver
import com.ditchoom.quic.quiche.core.edge.openStream
import com.ditchoom.quic.quiche.core.loop.LoopSet
import com.ditchoom.quic.quiche.core.loop.platformLinks
import com.ditchoom.quic.quiche.core.observe.LoopCounts
import com.ditchoom.quic.quiche.core.testing.HandClock
import com.ditchoom.quic.quiche.core.testing.LoopScheduling
import com.ditchoom.quic.quiche.core.testing.RealClock
import com.ditchoom.quic.quiche.core.testing.RealTime
import com.ditchoom.quic.quiche.core.testing.testNetStack
import com.ditchoom.quic.quiche.core.udp.buffers
import com.ditchoom.quic.quiche.ipv4HalfOf
import com.ditchoom.testkit.flight.recordedBlocking
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import org.junit.Rule
import java.net.InetSocketAddress
import java.net.StandardProtocolFamily
import java.nio.channels.DatagramChannel
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicLong
import kotlin.random.Random
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

private val realClock = RealClock(RealTime.LoopbackSocket)

/** The JVM-only rows of the core client against the core server: 1,024 connections and a wildcard server. */
class CoreServerEchoTests {
    @get:org.junit.Rule
    val noLeak: org.junit.rules.TestRule = NoServerLoopLeft()

    /** Client loops of this class's own, so connections it leaves ending never share a thread with another test's. */
    private val loops = LoopSet(2, clock = realClock, stack = testNetStack)

    @AfterTest
    fun closeLoops() = loops.close()

    @Test
    fun aThousandAndTwentyFourConcurrentConnectionsEchoOnOneServerLoop() = echoHerd(1_024, loops)

    @Test
    fun aWildcardServerAnswersIPv4AndIPv6Clients() =
        recordedBlocking {
            // The port is drawn as a serve draws it: on Darwin a wildcard bind to port 0 can be given a port whose IPv4 half
            // another program holds, and that program, not the server, then gets every IPv4 datagram.
            val drawn =
                when (val half = ipv4HalfOf(testNetStack.platformLinks(), 0)) {
                    is Ipv4Half.Free -> half.port
                    // Linux and Windows draw a port both halves of which are free themselves.
                    is Ipv4Half.NotProbed -> half.port
                    is Ipv4Half.Held -> error("port 0 is never held")
                }
            withCoreEchoServer(realClock, bind = wildcardV4(drawn)) { server ->
                val hosts = listOf("127.0.0.1") + if (hasIPv6Loopback()) listOf("::1") else emptyList()
                for (host in hosts) {
                    val client = connectCore(realClock, server.port, host = host, loops = loops)
                    try {
                        val payload = Random(host.length).nextBytes(10_000)
                        assertContentEquals(payload, echoOver(client.connection.openStream(), payload), "echo over $host")
                    } finally {
                        client.connection.close(QuicError.NoError)
                    }
                }
                assertEquals(hosts.size.toLong(), server.counts.accepted)
            }
        }

    private fun hasIPv6Loopback(): Boolean =
        runCatching {
            DatagramChannel.open(StandardProtocolFamily.INET6).use { it.bind(InetSocketAddress("::1", 0)) }
        }.isSuccess
}

/**
 * [connections] clients on [loops] connect at once to one server loop and each echoes 1 KiB on a stream of its own; every
 * setup first spends [setupCost] on the setup lane, as a slower host would. Every echo must come back, every connection
 * must be accepted and no Initial dropped; a failure names where the handshakes went.
 */
internal fun echoHerd(
    connections: Int,
    loops: LoopSet,
    setup: SetupWork = SetupWork.Free,
) = recordedBlocking {
    withCoreEchoServer(
        realClock,
        ServerConfig(admission = AdmissionBounds(perPass = 256, inProgress = 2_048), clocks = realClock.clocks),
    ) { server ->
        val connectedAfter = ConcurrentLinkedQueue<Long>()
        val laneHeld = AtomicLong()
        val setupsHeld = AtomicLong()
        val scheduled = LoopScheduling.snapshot()
        val process = LoopScheduling.snapshotAll()
        val collected = LoopScheduling.gcStats()
        val clockBefore = LoopScheduling.clockReport()
        val started = System.nanoTime()
        try {
            val echoed =
                (0 until connections)
                    .map { n ->
                        // Default: a client only suspends, and IO would wake a worker per client.
                        async(Dispatchers.Default) {
                            val client =
                                connectCore(
                                    realClock,
                                    server.port,
                                    loops = loops,
                                    timeout = HERD_CONNECT,
                                    clocks = setup.clocks,
                                    routeSource = { route ->
                                        // On the lane: the setup's share of a slow host's time, then the route.
                                        val began = System.nanoTime()
                                        setup.spend()
                                        laneHeld.addAndGet(System.nanoTime() - began)
                                        setupsHeld.incrementAndGet()
                                        route.routeSourceAddress()
                                    },
                                )
                            connectedAfter.add((System.nanoTime() - started) / NANOS_PER_MILLI)
                            try {
                                val payload = Random(n).nextBytes(1_024)
                                payload to echoOver(client.connection.openStream(), payload)
                            } finally {
                                client.connection.close(QuicError.NoError)
                            }
                        }
                    }.awaitAll()
            echoed.forEachIndexed { n, (sent, back) -> assertContentEquals(sent, back, "connection $n") }
            // One a copy of a first Initial started before its client came with a Retry's token was accepted and given up.
            assertEquals(connections.toLong(), server.counts.accepted - server.counts.leftForRetry)
            assertEquals(0L, server.counts.droppedAdmission, "Initials dropped at the in-progress bound")
            assertEquals(0L, server.counts.droppedBacklog, "Initials dropped at a full backlog")
            // Passing runs too, so the per-connection cost compares across runtimes (CI greps CORE-CPU).
            println(
                "CORE-CPU $connections echo connections in ${(System.nanoTime() - started) / NANOS_PER_MILLI} ms: " +
                    "${LoopScheduling.cpuPerConnection(process, connections)}; " +
                    "clock before: $clockBefore, after: ${LoopScheduling.clockReport()}; " +
                    "${LoopScheduling.gcSince(collected)}; server socket ${server.socket.buffers.receiveBytes} B " +
                    "receive buffer, drops=${server.socket.drops()}, " +
                    "${server.loop.counts.datagramsIn} in over ${server.loop.counts.passes} passes; " +
                    "server loop ${timing(server.loop.counts)}; loops ${LoopScheduling.since(scheduled)}",
            )
        } catch (failed: Throwable) {
            // What the server and its socket saw, so the next occurrence names where the handshakes went.
            val times = connectedAfter.sorted()
            val counts = server.counts
            val clientLoops = loops.countsOfStarted().joinToString { timing(it) }
            throw AssertionError(
                "$connections connections, ${times.size} connected after ${times.lastOrNull()} ms (median ${times.getOrNull(
                    times.size / 2,
                )}): " +
                    "accepted=${counts.accepted} leftForRetry=${counts.leftForRetry} retries=${counts.retriesSent} " +
                    "routed=${counts.routed} droppedAdmission=${counts.droppedAdmission} " +
                    "droppedBacklog=${counts.droppedBacklog} backlogged=${counts.backlogged} " +
                    "droppedUnknown=${counts.droppedUnknown} loopPasses=${server.loop.counts.passes} " +
                    "datagramsIn=${server.loop.counts.datagramsIn} datagramsOut=${server.loop.counts.datagramsOut} " +
                    "receiveFailures=${server.loop.counts.receiveFailures} truncated=${server.loop.counts.datagramsTruncated} " +
                    "sendRefusals=${server.loop.counts.sendRefusals} " +
                    "socket=${server.socket.buffers.receiveBytes} B receive buffer, drops=${server.socket.drops()}; " +
                    "heap ${heapMebibytes()}; " +
                    "server loop ${timing(server.loop.counts)}; client loops $clientLoops; " +
                    "scheduling ${LoopScheduling.since(scheduled)}; " +
                    "process ${LoopScheduling.cpuPerConnection(process, connections)}; " +
                    "clock before: $clockBefore, after: ${LoopScheduling.clockReport()}; " +
                    "${LoopScheduling.gcSince(collected)}; " +
                    "a route probe (open, bind, connect, close) takes ${probeMillis(server.port)} ms on this machine; " +
                    "${setupsHeld.get()} setups held the lane ${laneHeld.get() / NANOS_PER_MILLI} ms in all",
                failed,
            )
        }
    }
}

/**
 * What each setup of a herd spends on the setup lane before its route is probed, as a slower host's setups do. A bound that
 * counts real time is a bound on the machine the test runs on: [Counted] spends the cost on a clock that the connects'
 * deadlines read too, so the bound passes after the same number of setups however busy the machine is.
 */
internal sealed interface SetupWork {
    /** The clocks the connects' deadlines read. */
    val clocks: Clocks

    /** Spends the cost on the lane's thread. */
    fun spend()

    /**
     * No setup work, on a clock nothing moves: the connects' deadlines never pass by themselves, so how long the machine takes to
     * set up 1,024 sockets (10.8 ms each on a WSL2 host, 4.8 ms a connect on a Mac) decides how long the test runs, never whether it passes.
     */
    data object Free : SetupWork {
        override val clocks: Clocks = HandClock().clocks()

        override fun spend() = Unit
    }

    /** [cost] of [clock]'s time: the deadlines count it, and it passes only as setups spend it. */
    class Counted(
        private val clock: HandClock,
        private val cost: Duration,
    ) : SetupWork {
        override val clocks: Clocks = clock.clocks()

        private val done = AtomicLong()

        /** How many setups spent their cost. */
        val spent: Long get() = done.get()

        override fun spend() {
            done.incrementAndGet()
            clock.advance(cost)
        }
    }
}

/**
 * What one route probe costs here, in milliseconds: every client connection takes the process-wide probe gate, so
 * this is the pace the connections of a herd start at, at best.
 */
private fun probeMillis(port: Int): Double {
    val probes = 20
    val began = System.nanoTime()
    repeat(probes) {
        DatagramChannel.open().use { probe ->
            probe.bind(InetSocketAddress("0.0.0.0", 0))
            probe.connect(InetSocketAddress("127.0.0.1", port))
            probe.localAddress
        }
    }
    return (System.nanoTime() - began) / probes / NANOS_PER_MILLI.toDouble()
}

/** The Java heap in use against its limit: an allocation at the limit waits for a collection, which stalls a loop. */
private fun heapMebibytes(): String {
    val runtime = Runtime.getRuntime()
    return "${(runtime.totalMemory() - runtime.freeMemory()) shr 20} of ${runtime.maxMemory() shr 20} MiB"
}

/** How a loop spent its time: passes against waits, and its longest pass. */
private fun timing(counts: LoopCounts): String =
    "[${counts.passes} passes took ${counts.passNanos / NANOS_PER_MILLI} ms, " +
        "longest ${counts.longestPassNanos / NANOS_PER_MILLI} ms; " +
        "${counts.waits} waits took ${counts.waitNanos / NANOS_PER_MILLI} ms; ${counts.datagramsIn} in, ${counts.datagramsOut} out]"

private const val NANOS_PER_MILLI = 1_000_000L

/**
 * The bound on each connect of a herd: every one starts at once, so the last one's deadline holds only if the whole herd's
 * setups and handshakes fit in it. They are CPU-bound: on API 29's two-core x86_64 emulator a connection costs 15 to 19 ms
 * of process CPU (CORE-CPU of runs 46942921372 and 46954595701), so 1,024 need 7.7 to 9.7 s with both cores saturated, and
 * a slower host is slower in proportion. In run 47107028123 the host ran every CPU-bound test of the shard 1.3 to 2.1
 * times slower; the process used 95 % of both cores for 10.2 s and 678 had connected, none lost (no Initial dropped, the
 * server's loop waiting 15 % of the run), a pace that ends the herd at 15.4 s. Twice that.
 */
private val HERD_CONNECT = 30.seconds
