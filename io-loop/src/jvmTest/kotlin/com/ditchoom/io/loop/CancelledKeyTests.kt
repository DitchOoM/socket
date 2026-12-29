package com.ditchoom.io.loop

import java.nio.ByteBuffer
import java.nio.channels.Pipe
import java.nio.channels.SelectionKey
import java.nio.channels.Selector
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * A channel closed on another thread after the selector chose its key and before the loop read the key's ready ops:
 * forced by closing it inside that read ([ReadyOps]), on the closing thread, so the key is cancelled exactly there.
 * The key is skipped; the pass, the loop and the other channels on it go on.
 */
class CancelledKeyTests {
    private val pipes = ArrayList<Pipe>()

    @AfterTest
    fun closePipes() {
        for (p in pipes) {
            p.source().close()
            p.sink().close()
        }
    }

    private fun pipe(): Pipe = Pipe.open().also { it.source().configureBlocking(false) }.also { pipes += it }

    /** Reads ready ops, but first closes [victim] from another thread when its key comes up. */
    private class ClosesFirst(
        private val victim: Pipe.SourceChannel,
    ) : ReadyOps {
        @Volatile
        var closed = 0

        override fun of(key: SelectionKey): Int {
            if (key.channel() === victim && closed == 0) {
                thread(name = "closer") { victim.close() }.join(10_000)
                closed++
            }
            return key.readyOps()
        }
    }

    @Test
    fun aKeyCancelledBetweenSelectAndItsReadyOpsIsSkippedByTheKeySetScan() {
        val p = pipe()
        val readOps = ClosesFirst(p.source())
        val poller = SelectorPoller(SelectedKeys.BySet, readOps, Selector.open())
        poller.seat(SocketRef(p.source()), SelectionKey.OP_READ, 7)
        p.sink().write(ByteBuffer.wrap(byteArrayOf(1)))
        val ready = ReadyTokens(4)
        poller.await(NextDue.None, ready, Nanos(System.nanoTime()))
        assertEquals(1, readOps.closed, "the forced close ran inside the scan")
        assertEquals(0, ready.count, "a cancelled key reported ready")
        poller.close()
    }

    @Test
    fun aChannelClosedOnAnotherThreadWhileReadyLeavesTheLoopServingItsOtherChannels() {
        val doomed = pipe()
        val other = pipe()
        val readOps = ClosesFirst(doomed.source())
        val loop =
            ChannelLoop(
                "cancelled-key-loop",
                SelectorPoller(selectedKeysOfThisRuntime(), readOps, Selector.open()),
            ).also { it.start() }
        val heard = ArrayBlockingQueue<String>(16)
        val attached = ArrayBlockingQueue<Unit>(1)
        loop.submit(
            object : LoopTask() {
                override fun run(loop: ChannelLoop) {
                    loop.attach(doomed.source(), SelectionKey.OP_READ, Silent)
                    loop.attach(
                        other.source(),
                        SelectionKey.OP_READ,
                        object : ChannelSeat {
                            override fun ready(ops: Int) {
                                other.source().read(ByteBuffer.allocate(16))
                                heard.put("ready")
                            }

                            override fun loopStopped(end: LoopStopped) = heard.put("stopped: ${end.cause}")
                        },
                    )
                    attached.put(Unit)
                }

                override fun gone(end: LoopStopped) = attached.put(Unit)
            },
        )
        attached.poll(10, TimeUnit.SECONDS)!!
        doomed.sink().write(ByteBuffer.wrap(byteArrayOf(1)))
        while (readOps.closed == 0) Thread.onSpinWait()
        other.sink().write(ByteBuffer.wrap(byteArrayOf(2)))
        assertEquals("ready", heard.poll(10, TimeUnit.SECONDS))
        assertTrue(loop.isRunning, "the loop stopped")
    }

    private object Silent : ChannelSeat {
        override fun ready(ops: Int) = Unit

        override fun loopStopped(end: LoopStopped) = Unit
    }
}
