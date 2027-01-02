@file:OptIn(
    com.ditchoom.buffer.InternalBufferApi::class,
    com.ditchoom.transport.InternalSocketApi::class,
    com.ditchoom.io.InternalIoApi::class,
    com.ditchoom.sansio.ExperimentalSansIoApi::class,
)

package com.ditchoom.tcp

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.codec.EncodeContext
import com.ditchoom.buffer.managed
import com.ditchoom.io.chunk.InlineRun
import com.ditchoom.io.decode.DecodePolicy
import com.ditchoom.outcome.End
import com.ditchoom.sansio.Nanos
import com.ditchoom.testkit.FakeTcpConnection
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Runnable
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestCoroutineScheduler
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs

/**
 * What one connection's handlers may take of the thread they share with other connections. The test is that thread; every order is forced.
 */
class FrameFeedTurnsTests {
    private val scheduler = TestCoroutineScheduler()
    private var onLoop = false
    private val ends = ArrayList<End>()
    private var now = 0L

    private inner class Hand : com.ditchoom.sansio.Clock {
        override fun now(): Nanos = Nanos(now)

        override suspend fun sleepUntil(time: Nanos) = Unit
    }

    private fun feed(
        port: TestFeedPort,
        received: () -> Unit = {},
        onFrame: suspend (Tick, TcpReply) -> Unit,
    ): FrameFeed<Tick> {
        val codec = TickCodec()
        return FrameFeed(
            decoder = codec,
            framing = codec,
            maxFrameBytes = 4096.bytes,
            handler =
                object : TcpFrameHandler<Tick> {
                    override suspend fun onFrame(
                        value: Tick,
                        reply: TcpReply,
                    ) = onFrame(value, reply)

                    override fun onEnd(end: End) {
                        ends += end
                    }
                },
            link = FakeTcpConnection().connection,
            memory = BufferFactory.managed(),
            clock = Hand(),
            replyCap = 4096.bytes,
            heldBoundNanos = Long.MAX_VALUE,
            watch = { _, _ -> },
            sent = { },
            received = { received() },
            failed = { },
            policy = DecodePolicy(BUDGET, 1_000L, 1_000L, 1_000L),
            scope = CoroutineScope(StandardTestDispatcher(scheduler)),
        ).also { it.attach(port) }
    }

    private fun frames(count: Int): PlatformBuffer {
        val all = BufferFactory.managed().allocate((count * SMALL).bytes)
        repeat(count) { at ->
            val tick =
                Tick().also {
                    it.id = at + 1
                    it.payload = SMALL - TickCodec.HEADER
                }
            TickCodec().encode(all, tick, EncodeContext.Empty)
        }
        all.resetForRead()
        return all
    }

    private fun <R> onTheLoop(block: () -> R): R {
        onLoop = true
        return try {
            block()
        } finally {
            onLoop = false
        }
    }

    /** Any number of children started in the pass go on, in order, a bounded number in each turn of the thread. */
    @Test
    fun childrenOfAPassGoOnInOrderAndInTurns() {
        val port = TestFeedPort(onLoop = { onLoop })
        val order = ArrayList<Int>()
        val feed = feed(port) { _, _ -> coroutineScope { repeat(CHILDREN) { launch { order += it } } } }
        onTheLoop { feed.onChunk(frames(1)) }
        var most = 0
        while (port.posted.isNotEmpty()) {
            assertEquals(1, port.posted.size, "turns asked for at once")
            val before = order.size
            val turn = port.posted.removeAt(0)
            onTheLoop { turn.run() }
            most = maxOf(most, order.size - before)
        }
        scheduler.advanceUntilIdle()
        assertEquals(CHILDREN, order.size)
        assertEquals(true, order.indices.all { order[it] == it }, "the order the children were started in")
        assertEquals(InlineRun.LONGEST, most, "children in one turn")
        assertEquals(emptyList(), ends)
    }

    /** Children started by a handler that was resumed, not in a pass, take turns too. */
    @Test
    fun childrenOfAResumedHandlerTakeTurnsToo() {
        val port = TestFeedPort(onLoop = { onLoop })
        val gate = CompletableDeferred<Unit>()
        var ran = 0
        val feed =
            feed(port) { _, _ ->
                gate.await()
                coroutineScope { repeat(1_000) { launch { ran++ } } }
            }
        onTheLoop { feed.onChunk(frames(1)) }
        onTheLoop { gate.complete(Unit) }
        var most = 0
        while (port.posted.isNotEmpty()) {
            assertEquals(1, port.posted.size, "turns asked for at once")
            val before = ran
            val turn = port.posted.removeAt(0)
            onTheLoop { turn.run() }
            most = maxOf(most, ran - before)
        }
        assertEquals(1_000, ran)
        assertEquals(true, most <= InlineRun.LONGEST, "children in one turn: $most")
    }

    /** Children that take long: a turn ends once its time is spent. */
    @Test
    fun aTurnEndsWhenItsTimeIsSpent() {
        val port = TestFeedPort(onLoop = { onLoop })
        var ran = 0
        val feed =
            feed(port) { _, _ ->
                coroutineScope {
                    repeat(10) {
                        launch {
                            ran++
                            now += BUDGET
                        }
                    }
                }
            }
        onTheLoop { feed.onChunk(frames(1)) }
        val turn = port.posted.removeAt(0)
        onTheLoop { turn.run() }
        assertEquals(1, ran)
        assertEquals(listOf<Runnable>(turn), port.posted.toList())
    }

    private class Broken : Error("a bug")

    /** An [Error] in a pass ends its connection; the thread goes on. */
    @Test
    fun anErrorInAPassEndsItsConnectionOnly() {
        val feed = feed(TestFeedPort(onLoop = { onLoop }), received = { throw Broken() }) { _, _ -> }
        assertEquals(ChunkUse.Pause, onTheLoop { feed.onChunk(frames(1)) })
        assertIs<Broken>((ends.single() as End.Threw).cause)
    }

    /** The same as the pass sends, with a handler that waits: the chunk is the handler's until it returned. */
    @Test
    fun anErrorInThePassLeavesTheChunkToAHandlerThatWaits() {
        val back = ArrayList<PlatformBuffer>()
        val port = TestFeedPort(onLoop = { onLoop }, send = { _, _ -> throw Broken() }, givenBack = { back += it })
        val feed =
            feed(port) { t, reply ->
                if (t.id == 1) reply.send(t, TickCodec()) else CompletableDeferred<Unit>().await()
            }
        assertEquals(ChunkUse.Kept, onTheLoop { feed.onChunk(frames(2)) })
        assertIs<Broken>((ends.single() as End.Threw).cause)
        while (port.posted.isNotEmpty()) port.posted.removeAt(0).run()
        scheduler.advanceUntilIdle()
        assertEquals(1, back.size, "chunks given back, once the handler was cancelled")
    }

    private companion object {
        const val SMALL = 64
        const val BUDGET = 1_000L
        const val CHILDREN = 100_000
    }
}
