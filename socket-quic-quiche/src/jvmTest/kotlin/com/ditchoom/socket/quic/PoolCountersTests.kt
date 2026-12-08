@file:OptIn(com.ditchoom.buffer.pool.RawPoolApi::class)

package com.ditchoom.socket.quic

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.flow.ReadPolicy
import com.ditchoom.buffer.flow.WritePolicy
import com.ditchoom.buffer.pool.BufferPool
import com.ditchoom.socket.ApplicationProtocol
import com.ditchoom.socket.quic.core.edge.StreamWatch
import com.ditchoom.socket.quic.core.edge.StreamWatching
import com.ditchoom.socket.testkit.flight.recordedBlocking
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlin.test.Test
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

/**
 * What the process buffer pool did while streams gave their buffers back, in the shapes the speed runs use: how many
 * takes it served from its idle buffers (hits), how many allocated new native memory (misses), and the most it held idle.
 * Printed, not gated: counters, not timing.
 */

/** Counts, by capacity, the buffers out at once and the most that were, and the sends that parked for room. */
private class Counting {
    val watch = StreamWatch(::taken, ::returned, ::parked)

    private val out = java.util.TreeMap<Int, Int>()
    val peak = java.util.TreeMap<Int, Int>()
    private val total = java.util.TreeMap<Int, Int>()
    var parks = 0L
        private set

    @Synchronized
    fun taken(capacity: Int) {
        val now = out.merge(capacity, 1, Int::plus)!!
        if (now > (peak[capacity] ?: 0)) peak[capacity] = now
        val all = out.values.sum()
        if (all > (total[0] ?: 0)) total[0] = all
    }

    @Synchronized
    fun returned(capacity: Int) {
        out.merge(capacity, -1, Int::plus)
    }

    @Synchronized
    fun parked() {
        parks++
    }

    @Synchronized
    fun peakAll() = total[0] ?: 0
}

class PoolCountersTests {
    private val read = ReadPolicy.Bounded(1.minutes)
    private val write = WritePolicy.Bounded(1.minutes)

    private fun cert(name: String) =
        this::class.java.classLoader
            .getResource("certs/$name")!!
            .path

    private fun options(server: Boolean) =
        QuicOptions(
            applicationProtocols = listOf(ApplicationProtocol("bench")),
            verifyPeer = false,
            idleTimeout = IdleTimeout.After(5.minutes),
            flowControl =
                FlowControl(
                    initialMaxData = 64L shl 20,
                    initialMaxStreamDataBidiRemote = 16L shl 20,
                    initialMaxStreamDataBidiLocal = 16L shl 20,
                ),
            incomingStreams = if (server) IncomingStreams.Accept(bidirectional = QuicStreamLimit(5_000u)) else IncomingStreams.Refuse,
        )

    private fun filled(n: Int): PlatformBuffer =
        BufferFactory.Default.allocate(n).apply {
            writeByte(1)
            repeat(n - 1) { writeByte(7) }
            resetForRead()
        }

    private suspend fun serve(stream: QuicStream) {
        val (send, receive) = stream
        val reply = BufferFactory.Default.allocate(64 * 1024)
        var echo = true
        var first = true
        while (true) {
            val more =
                receive.seam
                    .read(read) {
                        if (first) {
                            first = false
                            echo = it.get(it.position()) == 1.toByte()
                        }
                        if (echo) {
                            reply.resetForWrite()
                            reply.write(it)
                        } else {
                            it.position(it.limit())
                        }
                    }.fold({ true }, { false })
            if (!more) break
            if (echo) {
                reply.resetForRead()
                send.seam.write(reply, policy = write)
            }
        }
        send.finish()
    }

    private suspend fun QuicStream.trip(m: PlatformBuffer) {
        m.position(0)
        m.setLimit(64)
        send.seam.write(m, policy = write)
        var got = 0
        while (got < 64) {
            receive.seam
                .read(read) {
                    got += it.remaining()
                    it.position(it.limit())
                }.fold({ }, { error("ended $it") })
        }
    }

    private fun shape(
        name: String,
        body: suspend (QuicConnection, () -> Unit) -> Unit,
    ) = recordedBlocking(Dispatchers.Default) {
        skipOnMissingNativeLib(PoolCountersTests::class) {
            val pool = BufferFactory.network() as BufferPool
            val counting = Counting()
            StreamWatching.install(counting.watch)
            val before = pool.stats()
            var warm = before
            serveQuic(
                QuicTlsConfig(certChainPath = cert("cert.crt"), privKeyPath = cert("cert.key")),
                options(true),
                port = 0,
            ) { listener ->
                coroutineScope {
                    launch { listener.handleConnections { c -> c.handleStreams { serve(it as QuicStream) } } }
                    val c = connectQuic("localhost", listener.port, options(false), timeout = 30.seconds).getOrElse { error("$it") }
                    body(c) { warm = pool.stats() }
                    c.close()
                    coroutineContext[kotlinx.coroutines.Job]!!.children.forEach { it.cancel() }
                }
            }
            StreamWatching.install(StreamWatch.Off)
            val after = pool.stats()
            println(
                "[pool counters] $name: most buffers out at once ${counting.peakAll()}, by capacity ${counting.peak}; sends parked for room ${counting.parks}",
            )
            println(
                "[pool counters] $name: hits ${after.poolHits - before.poolHits}, misses ${after.poolMisses - before.poolMisses}, " +
                    "idle now ${after.currentPoolSize}, peak idle ${after.peakPoolSize}; after the warm-up: " +
                    "hits ${after.poolHits - warm.poolHits}, misses ${after.poolMisses - warm.poolMisses}",
            )
        }
    }

    @Test
    fun manyStreamsOfSmallRoundTrips() =
        shape("1000 streams x 20 round trips of 64 B") { c, warmedUp ->
            coroutineScope {
                List(1000) {
                    async {
                        val s = c.openStream().getOrElse { e -> error("$e") }
                        val mine = filled(64)
                        repeat(5) { s.trip(mine) }
                        if (it == 0) warmedUp()
                        repeat(20) { s.trip(mine) }
                    }
                }.awaitAll()
            }
        }

    @Test
    fun sixtyFourBulkStreams() =
        shape("64 streams x 1 MiB bulk") { c, _ ->
            coroutineScope {
                List(64) {
                    async {
                        val (send, receive) = c.openStream().getOrElse { error("$it") }
                        val chunk =
                            BufferFactory.Default.allocate(64 * 1024).apply {
                                repeat(64 * 1024) { writeByte(7) }
                                resetForRead()
                            }
                        repeat(16) {
                            chunk.position(0)
                            chunk.setLimit(64 * 1024)
                            send.seam.write(chunk, policy = write)
                        }
                        send.finish()
                        while (receive.seam.read(read) { it.position(it.limit()) }.fold({ true }, { false })) Unit
                    }
                }.awaitAll()
            }
        }

    @Test
    fun whatASmallTakeGetsFromTheProcessPool() {
        val pool = BufferFactory.network() as BufferPool
        val taken = pool.acquireRaw(100)
        println("[pool counters] a take of 100 bytes gets ${taken.capacity} bytes")
        pool.releaseRaw(taken)
    }
}
