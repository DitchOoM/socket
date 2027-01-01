@file:OptIn(com.ditchoom.transport.InternalSocketApi::class, com.ditchoom.io.InternalIoApi::class)

package com.ditchoom.http.h2.server

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.managed
import com.ditchoom.buffer.pool.BufferPool
import com.ditchoom.http.h2.H2Code
import com.ditchoom.http.h2.client.Http2Peer
import com.ditchoom.http.pipe.PipeMemory
import com.ditchoom.http.server.HttpServerOptions
import com.ditchoom.http.serving.withDispatcher
import com.ditchoom.io.chunk.Staging
import com.ditchoom.io.read
import com.ditchoom.sansio.testkit.VirtualClock
import com.ditchoom.sansio.testkit.VirtualTransport
import com.ditchoom.transport.ConnectionScope
import com.ditchoom.transport.TransportConfig
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import java.lang.management.ManagementFactory
import javax.management.ObjectName
import kotlin.math.roundToLong
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFails
import kotlin.test.assertFailsWith
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlin.test.fail

/**
 * The staging memory the stream pipes of one connection share ([PipeMemory]): one pool for the connection, whatever stream joins bytes
 * in it, and no stream ever reads bytes another one wrote, however the reads were cut, thrown out of or cancelled.
 */
class Http2PipeMemoryTest {
    private class Rig(
        val peer: Http2ClientPeer,
        val owner: ConnectionScope,
        val exchanges: Channel<ServerExchangeHandle>,
    )

    private suspend fun rig(): Rig {
        val net = VirtualTransport(VirtualClock())
        val owner = ConnectionScope(CoroutineScope(SupervisorJob()), TransportConfig.Default.withEndWork(Dispatchers.Unconfined))
        val exchanges = Channel<ServerExchangeHandle>(Channel.UNLIMITED)
        val options = HttpServerOptions.Default.withDispatcher(Dispatchers.Unconfined)
        CoroutineScope(Dispatchers.Unconfined).launch {
            owner.serveHttp2(net, options) {
                exchanges.send(this as ServerExchangeHandle)
                awaitCancellation()
            }
        }
        val peer = Http2ClientPeer(net.open())
        peer.hello(Http2Peer.SETTINGS_INITIAL_WINDOW_SIZE to (1L shl 20))
        peer.windowUpdate(0, 1 shl 20)
        return Rig(peer, owner, exchanges)
    }

    private suspend fun ServerExchangeHandle.take(count: Int): String =
        request.body.read(atLeast = count) { readString(remaining) }.fold({ it }, { fail("no bytes: $it") })

    @Test
    fun twoStreamsJoiningAtOnceEachReadOnlyTheirOwnBytes() =
        runBlocking {
            val rig = rig()
            rig.peer.request(1, "POST")
            rig.peer.request(3, "POST")
            val first = rig.exchanges.receive()
            val second = rig.exchanges.receive()
            // Cut so that each read joins two pieces, and the two streams' pieces alternate on the connection.
            rig.peer.data(1, "aaa")
            rig.peer.data(3, "bbb")
            rig.peer.data(1, "ccc")
            rig.peer.data(3, "ddd")
            assertEquals("bbbddd", second.take(6))
            assertEquals("aaaccc", first.take(6))
            first.lane.askCut(H2Code.Cancel)
            second.lane.askCut(H2Code.Cancel)
        }

    @Test
    fun aReaderCancelledMidJoinLeavesNothingForTheNextStream() =
        runBlocking {
            val rig = rig()
            rig.peer.request(1, "POST")
            val doomed = rig.exchanges.receive()
            rig.peer.data(1, "old")
            // Waits for six bytes with three there: parked in the join, then cancelled.
            val reading = CoroutineScope(Dispatchers.Unconfined).launch(start = CoroutineStart.UNDISPATCHED) { doomed.take(6) }
            assertTrue(reading.isActive)
            reading.cancelAndJoin()
            rig.peer.rst(1, 8)
            rig.peer.request(3, "POST")
            val next = rig.exchanges.receive()
            rig.peer.data(3, "new")
            rig.peer.data(3, "est")
            assertEquals("newest", next.take(6))
            next.lane.askCut(H2Code.Cancel)
        }

    @Test
    fun aBlockThatThrowsLeavesNothingForTheNextStream() =
        runBlocking {
            val rig = rig()
            rig.peer.request(1, "POST")
            val first = rig.exchanges.receive()
            rig.peer.data(1, "aaa")
            rig.peer.data(1, "bbb")
            assertFailsWith<IllegalStateException> {
                first.request.body.read(atLeast = 6) {
                    readString(3)
                    error("the handler's block threw")
                }
            }
            first.lane.release()
            rig.peer.request(3, "POST")
            val next = rig.exchanges.receive()
            rig.peer.data(3, "xxx")
            rig.peer.data(3, "yyy")
            assertEquals("xxxyyy", next.take(6))
            next.lane.askCut(H2Code.Cancel)
        }

    @Test
    fun aConnectionOverAPlainFactoryKeepsOnePoolAndNoMoreThanTheCapIdle() {
        val memory = PipeMemory(BufferFactory.managed())
        val a = Staging(memory.factory)
        val b = Staging(memory.factory)
        assertEquals(0, memory.keptBuffers(), "nothing is made until a stream asks")
        val held = List(PipeMemory.MAX_KEPT * 3) { (if (it % 2 == 0) a else b).take(1024) }
        assertEquals(0, memory.keptBuffers(), "buffers in use are not kept")
        held.forEachIndexed { i, buffer -> (if (i % 2 == 0) a else b).giveBack(buffer) }
        assertTrue(memory.keptBuffers() in 1..PipeMemory.MAX_KEPT, "kept ${memory.keptBuffers()}, the cap is ${PipeMemory.MAX_KEPT}")
        memory.ended()
        assertEquals(0, memory.keptBuffers(), "the connection ended: nothing is kept")
    }

    @Test
    fun theLastStreamToCloseEmptiesThePoolAndAnEarlierOneDoesNot() {
        val memory = PipeMemory(BufferFactory.managed())
        val staging = Staging(memory.factory)
        memory.streamOpened()
        memory.streamOpened()
        staging.giveBack(staging.take(1024))
        assertEquals(1, memory.keptBuffers())
        memory.streamClosed()
        assertEquals(1, memory.keptBuffers(), "a stream is still open: its pool keeps the buffer")
        memory.streamClosed()
        assertEquals(0, memory.keptBuffers(), "no stream is open: nothing is kept")
    }

    // A tunnel (`acceptTunnel`) is a stream answered with `answerStreaming` that stays open as long as its handler: it counts as an open stream.
    @OptIn(com.ditchoom.http.InternalHttpApi::class, com.ditchoom.http.ExperimentalHttpApi::class, com.ditchoom.io.ExperimentalIoApi::class)
    @Test
    fun aStreamAnsweredAsATunnelKeepsThePoolFilledUntilItEnds() =
        runBlocking {
            val rig = rig()
            rig.peer.request(1, "POST")
            val tunnel = rig.exchanges.receive()
            val begun =
                tunnel.answerStreaming(
                    com.ditchoom.http.ResponseHead(
                        com.ditchoom.http.Status.Ok,
                        com.ditchoom.http.HttpVersion.Http2,
                        com.ditchoom.sansio.Fields.Empty,
                    ),
                )
            assertTrue(begun is StreamedAnswer.Begun, "the tunnel's answer began: $begun")
            val pipes = tunnel.lane.core.pipes
            // Another stream joins two pieces (a pooled buffer, given back) and ends while the tunnel is open: the pool keeps the buffer.
            rig.peer.request(3, "POST")
            val other = rig.exchanges.receive()
            rig.peer.data(3, "aaa")
            rig.peer.data(3, "bbb")
            assertEquals("aaabbb", other.take(6))
            other.lane.release()
            assertTrue(
                pipes.keptBuffers() > 0,
                "the tunnel is open: the last other stream's end does not empty the pool (${pipes.keptBuffers()})",
            )
            tunnel.lane.release()
            assertEquals(0, pipes.keptBuffers(), "the tunnel ended, nothing is open: the pool is empty")
        }

    @Test
    fun aFactoryThatIsAPoolIsUsedAsItIsAndNothingIsMade() {
        val pool = BufferPool.io
        val memory = PipeMemory(pool)
        assertSame(pool, memory.factory)
        assertEquals(0, memory.keptBuffers())
        memory.ended()
    }

    @Test
    fun aBufferGivenBackTwiceIsRefusedAndHandedToOneStreamOnly() {
        val staging = Staging(PipeMemory(BufferFactory.managed()).factory)
        val buffer = staging.take(1024)
        staging.giveBack(buffer)
        // The pool refuses the second give-back, so a late reader that returns what was returned cannot put one buffer in two streams' hands.
        assertFails { staging.giveBack(buffer) }
        val first = staging.take(1024)
        val second = staging.take(1024)
        assertTrue(first !== second, "one buffer given back twice was handed to two streams")
    }

    /**
     * What each of [EACH] more idle connections keeps alive, by class: the live objects before and after them. Only what every
     * connection holds counts, a whole number of objects of a class each, so what the rest of the process makes or drops in
     * between (a class loaded, another test's leftovers) is no part of it unless it is an object a connection.
     */
    private fun heldPerIdleConnection(served: (PipeMemory) -> Unit): Long {
        fun connections(count: Int): List<PipeMemory> = List(count) { PipeMemory(BufferFactory.managed()).also(served) }
        val warm = connections(WARM_IDLE)
        val before = LiveObjects.histogram()
        val more = connections(EACH)
        val after = LiveObjects.histogram()
        assertTrue(warm.size + more.size > 0)
        val held = heldByEach(LiveObjects.byClass(before), LiveObjects.byClass(after), EACH)
        println("[h2 idle connection] each holds " + held.joinToString { "${it.objects} x ${it.type} (${it.bytes} B)" })
        return held.sumOf { it.bytes }
    }

    @Test
    fun whatTheProcessMakesBesideTheConnectionsIsNotTheirs() {
        val before = mapOf("Pipe" to LiveObjects.Row(500, 12_000), "byte[]" to LiveObjects.Row(90_000, 9_000_000))
        val after =
            mapOf(
                "Pipe" to LiveObjects.Row(2_500, 60_000), // one of 24 B each
                "byte[]" to LiveObjects.Row(90_900, 9_228_000), // 228 kB from elsewhere, which read as 114 B a connection
                "Loaded" to LiveObjects.Row(1, 40_000),
            )
        assertEquals(listOf(HeldByEach("Pipe", 1, 24)), heldByEach(before, after, 2_000))
    }

    @Test
    fun anIdleConnectionWhoseStreamsNeverJoinedHoldsNoPool() {
        val held =
            heldPerIdleConnection {
                // Streams came and went, each with its staging, and no read had to join pieces.
                repeat(3) { _ -> Staging(it.factory) }
            }
        println("[h2 idle connection] $held B held by an idle connection whose streams never joined (was 0 B)")
        assertTrue(held <= NO_POOL_MAX_BYTES, "an idle connection holds $held B, over the pinned $NO_POOL_MAX_BYTES B")
    }

    @Test
    fun anIdleConnectionThatJoinedOnceHoldsItsPoolAndNoBuffer() {
        val held =
            heldPerIdleConnection {
                // One stream joined a frame and closed: the buffer went back to the pool and the last close emptied it.
                it.streamOpened()
                val staging = Staging(it.factory)
                staging.giveBack(staging.take(IDLE_JOIN_BYTES))
                it.streamClosed()
            }
        println("[h2 idle connection] $held B held by an idle connection that joined once (was 0 B: each stream's own pool died with it)")
        assertTrue(held <= JOINED_MAX_BYTES, "an idle connection holds $held B, over the pinned $JOINED_MAX_BYTES B")
    }

    private companion object {
        const val IDLE_JOIN_BYTES = 8192
        const val WARM_IDLE = 500
        const val EACH = 2_000
        const val NO_POOL_MAX_BYTES = 96L
        const val JOINED_MAX_BYTES = 3_700L
    }
}

/** One class's part of what each connection holds: [objects] of [type], [bytes] in all. */
private data class HeldByEach(
    val type: String,
    val objects: Long,
    val bytes: Long,
)

private fun heldByEach(
    before: Map<String, LiveObjects.Row>,
    after: Map<String, LiveObjects.Row>,
    connections: Int,
): List<HeldByEach> =
    after.mapNotNull { (type, now) ->
        val was = before[type] ?: LiveObjects.Row(0, 0)
        val made = now.instances - was.instances
        val each = (made.toDouble() / connections).roundToLong()
        if (each <= 0) null else HeldByEach(type, each, each * (now.bytes - was.bytes) / made)
    }

/**
 * The objects alive in this JVM after a full collection, by class, as the JVM itself counts them. A reading is kept as the one text it is
 * and taken apart after the last one ([byClass]): a table of it, an entry for each class, would be counted by the next reading.
 */
private object LiveObjects {
    data class Row(
        val instances: Long,
        val bytes: Long,
    )

    fun histogram(): String =
        ManagementFactory.getPlatformMBeanServer().invoke(
            ObjectName("com.sun.management:type=DiagnosticCommand"),
            "gcClassHistogram",
            arrayOf<Any>(emptyArray<String>()),
            arrayOf("[Ljava.lang.String;"),
        ) as String

    /** Its rows, each `12:  2500  60000  com.example.Type (module)`. */
    fun byClass(histogram: String): Map<String, Row> {
        val rows = histogram.lines().map { it.trim().split(Regex("\\s+")) }.filter { it.size >= 4 && it[0].endsWith(":") }
        check(rows.isNotEmpty()) { "the JVM answered no class histogram: $histogram" }
        return rows.associate { it[3] to Row(it[1].toLong(), it[2].toLong()) }
    }
}
