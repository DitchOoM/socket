@file:OptIn(InternalBufferApi::class, InternalSocketApi::class, InternalIoApi::class, ExperimentalSansIoApi::class)

package com.ditchoom.tcp

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.BufferWrapper
import com.ditchoom.buffer.ByteCount
import com.ditchoom.buffer.ByteOrder
import com.ditchoom.buffer.CloseableBuffer
import com.ditchoom.buffer.InternalBufferApi
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.managed
import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.decode.DecodePolicy
import com.ditchoom.outcome.End
import com.ditchoom.outcome.EndCode
import com.ditchoom.sansio.Clock
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.Nanos
import com.ditchoom.testkit.FakeTcpConnection
import com.ditchoom.transport.InternalSocketApi
import kotlinx.coroutines.CancellableContinuation
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Runnable
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import org.jetbrains.lincheck.LincheckAssertionError
import org.jetbrains.lincheck.datastructures.ModelCheckingOptions
import org.jetbrains.lincheck.datastructures.Operation
import org.jetbrains.lincheck.datastructures.Validate
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.coroutines.CoroutineContext
import kotlin.test.Test
import kotlin.test.assertFailsWith

/**
 * The connection's thread and two workers over the real [FrameFeed]: chunks that end in the middle of a frame, frames for the
 * connection's thread and frames for a worker, replies the socket keeps for a while, and the end. In every order of them: one
 * frame is handled at a time, in the sender's order; memory goes back once, after its last user; and when the
 * connection is over and nobody runs, all of it is back.
 *
 * [HandledTwiceAtOnceModel] is the control: a handler that a worker calls beside the feed. It must fail.
 */
internal abstract class FrameFeedModel {
    private val out = AtomicInteger()
    private val underAReader = AtomicInteger()
    private val inHandler = AtomicInteger()
    private val together = AtomicInteger()
    private val outOfOrder = AtomicInteger()
    private val last = AtomicInteger()
    private val ended = AtomicBoolean()

    /** Set once the feed may leave frames without an answer. */
    protected val cut = AtomicBoolean()
    private val work = ConcurrentLinkedQueue<Runnable>()
    private val sending = ConcurrentLinkedQueue<Runnable>()

    /** Who is the connection's thread, while it is in the feed: the tool's threads run the workers too. */
    @Volatile
    private var loop: Thread? = null
    private var next = 0

    private val memory =
        object : BufferFactory by BufferFactory.managed() {
            override fun allocate(
                size: ByteCount,
                byteOrder: ByteOrder,
            ): PlatformBuffer {
                out.incrementAndGet()
                return Watched(BufferFactory.managed().allocate(size, byteOrder))
            }
        }

    private inner class Watched(
        private val inner: PlatformBuffer,
    ) : PlatformBuffer by inner,
        CloseableBuffer,
        BufferWrapper {
        private val freed = AtomicBoolean()
        override val isFreed: Boolean get() = freed.get()

        override fun wrapped(): PlatformBuffer = inner

        override fun readInt(): Int {
            if (freed.get()) underAReader.incrementAndGet()
            return inner.readInt()
        }

        override fun freeNativeMemory() {
            if (!freed.compareAndSet(false, true)) underAReader.incrementAndGet()
            out.decrementAndGet()
        }
    }

    private val workers =
        object : CoroutineDispatcher() {
            override fun dispatch(
                context: CoroutineContext,
                block: Runnable,
            ) {
                work.add(block)
            }
        }

    private object Still : Clock {
        override fun now(): Nanos = Nanos(0L)

        override suspend fun sleepUntil(time: Nanos) = Unit
    }

    protected fun handled(tick: Tick) {
        if (inHandler.incrementAndGet() != 1) together.incrementAndGet()
        if (last.getAndSet(tick.id) != tick.id - 1) outOfOrder.incrementAndGet()
        inHandler.decrementAndGet()
    }

    /** What the handler does with a frame: it answers, and a reply that finds no room or another's turn waits. */
    protected open suspend fun handle(
        tick: Tick,
        reply: TcpReply,
    ) {
        handled(tick)
        answer(tick.id, reply)
    }

    protected suspend fun answer(
        id: Int,
        reply: TcpReply,
    ) = reply.send(TickCodec.HEADER.bytes) {
        it.writeInt(TickCodec.HEADER)
        it.writeInt(id)
    }

    private val codec = TickCodec()
    private val link = FakeTcpConnection()

    /** The answers the socket was given, in no order of the two ways there are. */
    private val answered = ConcurrentLinkedQueue<Int>()

    private fun answersIn(bytes: ReadBuffer) {
        while (bytes.remaining() > 0) {
            bytes.readInt()
            answered.add(bytes.readInt())
        }
    }

    protected val feed =
        FrameFeed(
            decoder = codec,
            framing = codec,
            maxFrameBytes = 1024.bytes,
            handler = { t, reply -> handle(t, reply) },
            link = link.connection,
            memory = memory,
            clock = Still,
            replyCap = 64.bytes,
            heldBoundNanos = Long.MAX_VALUE,
            watch = { _, _ -> },
            sent = { },
            received = { },
            failed = { },
            // A frame of up to SMALL bytes is the connection's thread's, a larger one a worker's.
            policy = DecodePolicy(SMALL.toLong(), 1_000L, 1_000L, 1_000L),
            scope = CoroutineScope(workers),
        ).also {
            it.attach(
                TestFeedPort(
                    onLoop = { Thread.currentThread() === loop },
                    send = { bytes, out ->
                        sending.add(
                            Runnable {
                                answersIn(bytes)
                                out.sent()
                            },
                        )
                        false
                    },
                ),
            )
        }

    /** The connection's thread read the first [bytes] of what the peer sent and has not been read. */
    private fun chunk(bytes: ReadBuffer) {
        loop = Thread.currentThread()
        feed.onChunk(bytes as PlatformBuffer)
        loop = null
    }

    private fun frames(vararg sizes: Int): PlatformBuffer {
        val all = BufferFactory.managed().allocate(sizes.sum().bytes)
        for (size in sizes) {
            all.writeInt(size)
            all.writeInt(++next)
            // Fresh memory is zero: no loop of the model's own, which the tool would take for a thread that waits.
            all.position(all.position() + size - TickCodec.HEADER)
        }
        all.resetForRead()
        return all
    }

    private var rest: PlatformBuffer? = null

    /** A frame for a worker, whole or the rest of the one [part] began. */
    @Operation(nonParallelGroup = "loop")
    fun large() {
        val held = rest ?: frames(LARGE)
        rest = null
        held.setLimit(held.capacity)
        chunk(held)
    }

    /** The first bytes of a frame for a worker, behind a small frame. */
    @Operation(nonParallelGroup = "loop")
    fun part() {
        if (rest != null) return large()
        val both = frames(SMALL, LARGE)
        both.setLimit(SMALL + 12)
        chunk(both)
        rest = both
    }

    /** Two small frames in one chunk. */
    @Operation(nonParallelGroup = "loop")
    fun pair() {
        if (rest != null) return large()
        chunk(frames(SMALL, SMALL))
    }

    /** This side ends the connection, from any thread. */
    @Operation(runOnce = true)
    fun cut() {
        cut.set(true)
        feed.onEnd(End.WeClosed(EndCode.None))
        ended.set(true)
    }

    @Operation(nonParallelGroup = "loop", runOnce = true)
    fun end() {
        loop = Thread.currentThread()
        feed.onEnd(End.PeerFinished)
        loop = null
        ended.set(true)
    }

    /** A worker takes what is due, until nothing is. */
    @Operation
    open fun worker() {
        while (true) (work.poll() ?: return).run()
    }

    /** The socket is done with the replies it was given. */
    @Operation
    fun socket() {
        (sending.poll() ?: return).run()
    }

    /** Work that nobody has taken yet. */
    protected open fun due(): Runnable? = work.poll() ?: sending.poll()

    @Validate
    fun everyFrameOnceInOrderAndTheMemoryBack() {
        while (true) (due() ?: break).run()
        check(together.get() == 0) { "two frames were handled at once" }
        check(outOfOrder.get() == 0) { "a frame was handled out of the sender's order" }
        check(underAReader.get() == 0) { "a buffer was used out of turn" }
        check(!ended.get() || out.get() == 0) { "${out.get()} buffers kept after the end" }
        answersIn(link.sent)
        val answers = answered.sorted()
        check(answers == answers.distinct()) { "answers sent twice: $answers" }
        check(cut.get() || answers == (1..last.get()).toList()) { "answers $answers of ${last.get()} frames" }
    }

    private companion object {
        const val SMALL = 16
        const val LARGE = 32
    }
}

internal class RealFrameFeedModel : FrameFeedModel()

/** Every second frame is answered inside `withContext`, on a thread that is [elsewhere]. */
internal open class AnsweredElsewhereModel : FrameFeedModel() {
    private val elsewhere = ConcurrentLinkedQueue<Runnable>()
    private val there =
        object : CoroutineDispatcher() {
            override fun dispatch(
                context: CoroutineContext,
                block: Runnable,
            ) {
                elsewhere.add(block)
            }
        }

    override suspend fun handle(
        tick: Tick,
        reply: TcpReply,
    ) {
        handled(tick)
        val id = tick.id
        if (id % 2 == 0) withContext(there) { answer(id, reply) } else answer(id, reply)
    }

    @Operation
    fun elsewhere() {
        (elsewhere.poll() ?: return).run()
    }

    override fun due(): Runnable? = super.due() ?: elsewhere.poll()
}

/** [AnsweredElsewhereModel], and the handler throws at the third frame, with answers before it on their way. */
internal class ThrowsAtTheThirdModel : AnsweredElsewhereModel() {
    override suspend fun handle(
        tick: Tick,
        reply: TcpReply,
    ) {
        if (tick.id == 3) {
            cut.set(true)
            throw IllegalStateException("the third frame")
        }
        super.handle(tick, reply)
    }
}

/** The handler waits at every second frame until [answered]. */
internal class WaitingModel : FrameFeedModel() {
    private val waits = AtomicReference<CancellableContinuation<Unit>?>()

    override suspend fun handle(
        tick: Tick,
        reply: TcpReply,
    ) {
        handled(tick)
        val id = tick.id
        if (id % 2 == 0) suspendCancellableCoroutine { waits.set(it) }
        answer(id, reply)
    }

    /** What the waiting handler waited for is there. */
    @Operation
    fun answered() {
        waits.getAndSet(null)?.resumeWith(Result.success(Unit))
    }

    override fun due(): Runnable? = super.due() ?: waits.getAndSet(null)?.let { Runnable { it.resumeWith(Result.success(Unit)) } }
}

internal class HandledTwiceAtOnceModel : FrameFeedModel() {
    override fun worker() {
        super.worker()
        handled(Tick().also { it.id = 1 })
    }
}

class FrameFeedLincheckTest {
    private fun options() = ModelCheckingOptions().iterations(0).invocationsPerIteration(2_000)

    /** A worker that found nothing more to do beside a chunk that wakes the next one. */
    @Test
    fun aWorkerThatLeavesBesideTheNextOne() =
        options()
            .addCustomScenario {
                initial { actor(FrameFeedModel::large) }
                parallel {
                    thread { actor(FrameFeedModel::worker) }
                    thread {
                        actor(FrameFeedModel::part)
                        actor(FrameFeedModel::large)
                    }
                    thread { actor(FrameFeedModel::worker) }
                }
            }.check(RealFrameFeedModel::class.java)

    /** The end, beside a worker in a frame that came in two chunks. */
    @Test
    fun theEndBesideAWorker() =
        options()
            .addCustomScenario {
                initial {
                    actor(FrameFeedModel::part)
                    actor(FrameFeedModel::large)
                }
                parallel {
                    thread { actor(FrameFeedModel::worker) }
                    thread {
                        actor(FrameFeedModel::large)
                        actor(FrameFeedModel::end)
                    }
                    thread { actor(FrameFeedModel::socket) }
                }
            }.check(RealFrameFeedModel::class.java)

    /** A handler whose answer comes from another thread, beside the pass that sends the answer before it, and beside further chunks. */
    @Test
    fun anAnswerFromAnotherThreadBesideThePass() =
        options()
            .addCustomScenario {
                parallel {
                    thread {
                        actor(FrameFeedModel::pair)
                        actor(FrameFeedModel::pair)
                    }
                    thread {
                        actor(AnsweredElsewhereModel::elsewhere)
                        actor(FrameFeedModel::worker)
                    }
                    thread { actor(FrameFeedModel::socket) }
                }
            }.check(AnsweredElsewhereModel::class.java)

    /** The same, and this side ends the connection meanwhile. */
    @Test
    fun aCloseBesideAnAnswerFromAnotherThread() =
        options()
            .addCustomScenario {
                parallel {
                    thread { actor(FrameFeedModel::pair) }
                    thread {
                        actor(AnsweredElsewhereModel::elsewhere)
                        actor(FrameFeedModel::socket)
                    }
                    thread {
                        actor(FrameFeedModel::cut)
                        actor(FrameFeedModel::worker)
                    }
                }
            }.check(AnsweredElsewhereModel::class.java)

    /** The sender's end, beside an answer from another thread and one the socket has. */
    @Test
    fun theEndBesideAnAnswerFromAnotherThread() =
        options()
            .addCustomScenario {
                parallel {
                    thread {
                        actor(FrameFeedModel::pair)
                        actor(FrameFeedModel::end)
                    }
                    thread {
                        actor(AnsweredElsewhereModel::elsewhere)
                        actor(FrameFeedModel::worker)
                    }
                    thread { actor(FrameFeedModel::socket) }
                }
            }.check(AnsweredElsewhereModel::class.java)

    /** A handler that throws while answers before its frame are on their way, and a close. */
    @Test
    fun aThrowBesideAnswersOnTheirWayAndAClose() =
        options()
            .addCustomScenario {
                initial { actor(FrameFeedModel::pair) }
                parallel {
                    thread {
                        actor(AnsweredElsewhereModel::elsewhere)
                        actor(FrameFeedModel::worker)
                    }
                    thread { actor(FrameFeedModel::large) }
                    thread {
                        actor(FrameFeedModel::socket)
                        actor(FrameFeedModel::cut)
                    }
                }
            }.check(ThrowsAtTheThirdModel::class.java)

    /** A handler that waits, resumed while the pass it waits in still sends, beside chunks and a worker. */
    @Test
    fun aWaitingHandlerIsAnsweredBesideThePass() =
        options()
            .addCustomScenario {
                parallel {
                    thread {
                        actor(FrameFeedModel::part)
                        actor(FrameFeedModel::large)
                        actor(FrameFeedModel::part)
                    }
                    thread {
                        actor(WaitingModel::answered)
                        actor(FrameFeedModel::worker)
                    }
                    thread { actor(FrameFeedModel::socket) }
                }
            }.check(WaitingModel::class.java)

    /** The end, beside a handler that waits, its answer and the socket with replies. */
    @Test
    fun theEndBesideAWaitingHandler() =
        options()
            .addCustomScenario {
                initial {
                    actor(FrameFeedModel::part)
                    actor(FrameFeedModel::large)
                }
                parallel {
                    thread { actor(FrameFeedModel::worker) }
                    thread {
                        actor(FrameFeedModel::part)
                        actor(FrameFeedModel::end)
                    }
                    thread {
                        actor(WaitingModel::answered)
                        actor(FrameFeedModel::socket)
                    }
                }
            }.check(WaitingModel::class.java)
}

class HandledTwiceAtOnceLincheckTest {
    @Test
    fun aFrameHandledBesideAnotherIsCaught() {
        assertFailsWith<LincheckAssertionError> {
            ModelCheckingOptions()
                .iterations(0)
                .invocationsPerIteration(2_000)
                .addCustomScenario {
                    initial { actor(FrameFeedModel::large) }
                    parallel {
                        thread { actor(FrameFeedModel::worker) }
                        thread { actor(FrameFeedModel::worker) }
                    }
                }.check(HandledTwiceAtOnceModel::class.java)
        }.let { }
    }
}
