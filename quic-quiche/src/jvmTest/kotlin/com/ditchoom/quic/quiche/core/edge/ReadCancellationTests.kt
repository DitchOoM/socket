package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.ByteCount
import com.ditchoom.buffer.ByteOrder
import com.ditchoom.buffer.CloseableBuffer
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.deterministic
import com.ditchoom.buffer.freeIfNeeded
import com.ditchoom.io.testkit.bufferOrNull
import com.ditchoom.outcome.Outcome
import com.ditchoom.quic.QuicError
import com.ditchoom.quic.QuicStreamId
import com.ditchoom.quic.quiche.QuicByteStream
import com.ditchoom.quic.quiche.core.conn.CallerPlace
import com.ditchoom.quic.quiche.core.conn.ConnWork
import com.ditchoom.quic.quiche.core.conn.Inside
import com.ditchoom.quic.quiche.core.life.ConnEnd
import com.ditchoom.quic.quiche.core.stream.Nobody
import com.ditchoom.testkit.flight.holdingALoopOnPurpose
import com.ditchoom.testkit.flight.recordedBlocking
import com.ditchoom.testsuite.quic.skipOnMissingNativeLib
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import java.util.Collections
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.Continuation
import kotlin.coroutines.ContinuationInterceptor
import kotlin.coroutines.CoroutineContext
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.test.fail
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * A read's cancellation against its delivery: whatever buffer a read takes from the caller's factory is either seen by
 * the caller or freed, and a cancelled read leaves its stream. The caller runs on a dispatcher whose tasks the test runs
 * by hand, so the window between the connection resuming the caller and the caller running is held open on purpose.
 */
class ReadCancellationTests {
    @Test
    fun aReadDeliveredToACallerCancelledBeforeItRanFreesTheBuffer() =
        withTrackedClient { client, factory ->
            val stream = client.connection.openStream()
            val caller = HeldDispatcher()
            val outcome = CompletableDeferred<Result<Outcome<ReadBuffer>>>()
            val reader = CoroutineScope(caller + Job()).launch { outcome.complete(runCatching { stream.read(30.seconds) }) }
            caller.runAll()
            stream.writeAvailable(payload(), 10.seconds)
            // The echo resumes the parked read: the resume is a task on the caller's dispatcher, not run yet.
            val resumed = caller.next(10.seconds) ?: fail("the echo never resumed the parked read")
            reader.cancel()
            resumed.run()
            caller.runAll()
            assertIs<CancellationException>(
                outcome.await().exceptionOrNull(),
                "a read resumed after its caller was cancelled: ${outcome.await()}",
            )
            closeAndAssertEveryReadBufferFreed(client, factory)
        }

    /**
     * The caller's job was cancelled before it read. The connection takes the read back as soon as it is handed it, and the
     * caller either parks first, and is resumed on its dispatcher, or finds the answer landed, and goes on in place: both
     * are right, and which one a run gets depends on the loop thread against the caller's, so the wait is for the outcome
     * by either way. The two tests after this one hold each order.
     */
    @Test
    fun aReadWhoseCallerWasAlreadyCancelledLeavesItsStream() =
        withTrackedClient { client, factory ->
            val stream = client.connection.openStream()
            val caller = HeldDispatcher()
            val outcome = readOfACancelledCaller(caller, stream)
            caller.runUntil(outcome, 10.seconds) ?: fail("a read of a cancelled caller never ended")
            assertIs<CancellationException>(outcome.await().exceptionOrNull())
            assertEquals(Nobody, readerOf(client, stream.streamId))
            assertEchoes(stream)
            closeAndAssertEveryReadBufferFreed(client, factory)
        }

    /**
     * The connection takes the read back, and answers it, before the caller parks: the caller finds the answer landed and
     * goes on in place, so nothing is queued on its dispatcher. Held by making the caller wait, as it is about to park,
     * for a question that is queued on the connection behind the take-back.
     */
    @Test
    fun aReadWhoseCallerWasAlreadyCancelledEndsInPlaceWhenTheConnectionTookItBackBeforeItParked() =
        withTrackedClient { client, factory ->
            val stream = client.connection.openStream()
            val caller = HeldDispatcher()
            val outcome =
                readOfACancelledCaller(BeforeParking(caller) { readerOf(client, stream.streamId) }, stream)
            assertTrue(outcome.isCompleted, "the caller waited though its read had been taken back already")
            assertEquals(0, caller.queued(), "a caller that never parked was resumed through its dispatcher")
            assertIs<CancellationException>(outcome.await().exceptionOrNull())
            assertEquals(Nobody, readerOf(client, stream.streamId))
            assertEchoes(stream)
            closeAndAssertEveryReadBufferFreed(client, factory)
        }

    /**
     * The caller parks before the connection takes the read back, which is held by keeping the connection busy until the
     * caller has parked: the take-back resumes the caller through its dispatcher.
     */
    @Test
    fun aReadWhoseCallerWasAlreadyCancelledIsResumedOnItsDispatcherWhenItParkedFirst() =
        withTrackedClient { client, factory ->
            val stream = client.connection.openStream()
            val caller = HeldDispatcher()
            val busy = ConnectionHeld()
            client.conn.submit(busy, CallerPlace.HandToLoop)
            assertTrue(busy.running.await(10, TimeUnit.SECONDS), "the connection never ran the work that holds it")
            val outcome = readOfACancelledCaller(caller, stream)
            assertTrue(!outcome.isCompleted, "the caller ended before the connection took its read back")
            busy.release.countDown()
            (caller.next(10.seconds) ?: fail("a parked read of a cancelled caller never resumed it")).run()
            caller.runAll()
            assertIs<CancellationException>(outcome.await().exceptionOrNull())
            assertEquals(Nobody, readerOf(client, stream.streamId))
            assertEchoes(stream)
            closeAndAssertEveryReadBufferFreed(client, factory)
        }

    /** Starts a read whose caller's job is cancelled already, in place; returns what the caller ends with. */
    private fun readOfACancelledCaller(
        caller: CoroutineContext,
        stream: QuicByteStream,
    ): CompletableDeferred<Result<Outcome<ReadBuffer>>> {
        val outcome = CompletableDeferred<Result<Outcome<ReadBuffer>>>()
        val job = Job()
        job.cancel()
        CoroutineScope(caller + job).launch(start = kotlinx.coroutines.CoroutineStart.UNDISPATCHED) {
            outcome.complete(runCatching { stream.read(30.seconds) })
        }
        return outcome
    }

    /** [held] as the caller's dispatcher, running [beforeParking] on the caller's thread as each of its waits is about to begin. */
    private class BeforeParking(
        private val held: HeldDispatcher,
        private val beforeParking: () -> Unit,
    ) : AbstractCoroutineContextElement(ContinuationInterceptor),
        ContinuationInterceptor {
        override fun <T> interceptContinuation(continuation: Continuation<T>): Continuation<T> {
            beforeParking()
            return held.interceptContinuation(continuation)
        }
    }

    /** Holds the connection's loop inside this work until [release]. */
    private class ConnectionHeld : ConnWork() {
        val running = CountDownLatch(1)
        val release = CountDownLatch(1)

        override fun run(inside: Inside) {
            running.countDown()
            holdingALoopOnPurpose("the connection's loop is held so the read parks before the caller's cancel reaches it") {
                release.await(30, TimeUnit.SECONDS)
            }
        }

        override fun gone(end: ConnEnd) = Unit
    }

    @Test
    fun aParkedReadCancelledByATimeoutLeavesItsStreamAndRaisesTheTimeout() =
        withTrackedClient { client, factory ->
            val stream = client.connection.openStream()
            val outcome = runCatching { withTimeout(100.milliseconds) { stream.read(Duration.INFINITE) } }
            assertIs<TimeoutCancellationException>(outcome.exceptionOrNull(), "a read cancelled by withTimeout: $outcome")
            assertEquals(Nobody, readerOf(client, stream.streamId), "the cancelled read still waits on its stream")
            assertEchoes(stream)
            closeAndAssertEveryReadBufferFreed(client, factory)
        }

    /**
     * A cancelled read has left its stream by the time its caller resumes. The caller runs unconfined and is cancelled
     * from a thread with no event loop; the connection takes the read back and resumes the caller on its loop, where what
     * the caller asks the connection next is queued behind the take-back, as a read it starts next would be.
     */
    @Test
    fun aCancelledReadHasLeftItsStreamWhenItsCallerResumes() =
        withTrackedClient { client, factory ->
            val stream = client.connection.openStream()
            val seenOnResume = CompletableFuture<CompletableFuture<Any>>()
            val reader =
                CoroutineScope(Dispatchers.Unconfined + Job()).launch {
                    try {
                        stream.read(Duration.INFINITE)
                    } catch (cancelled: CancellationException) {
                        seenOnResume.complete(askReader(client, stream.streamId))
                        throw cancelled
                    }
                }
            assertTrue(eventually(10.seconds) { readerOf(client, stream.streamId) !== Nobody }, "the read never parked")
            thread { reader.cancel() }.join()
            assertEquals(
                Nobody,
                seenOnResume.get(10, TimeUnit.SECONDS).get(10, TimeUnit.SECONDS),
                "the resumed caller found its cancelled read still on the stream",
            )
            assertEchoes(stream)
            closeAndAssertEveryReadBufferFreed(client, factory)
        }

    @Test
    fun aParkedReadWhoseCallerIsCancelledResumesThatCallerAndLeavesItsStream() =
        withTrackedClient { client, factory ->
            val stream = client.connection.openStream()
            val caller = HeldDispatcher()
            val outcome = CompletableDeferred<Result<Outcome<ReadBuffer>>>()
            val reader = CoroutineScope(caller + Job()).launch { outcome.complete(runCatching { stream.read(30.seconds) }) }
            caller.runAll()
            reader.cancel()
            val resumed = caller.next(10.seconds) ?: fail("a cancelled parked read never resumed its caller")
            resumed.run()
            caller.runAll()
            assertIs<CancellationException>(outcome.await().exceptionOrNull())
            assertEquals(Nobody, readerOf(client, stream.streamId), "the cancelled read still waits on its stream")
            assertEchoes(stream)
            closeAndAssertEveryReadBufferFreed(client, factory)
        }

    private suspend fun assertEchoes(stream: QuicByteStream) {
        stream.writeAvailable(payload(), 10.seconds)
        val back = stream.read(10.seconds)
        val backBytes = back.bufferOrNull() ?: fail("the stream echoed nothing after a cancelled read: $back")
        assertEquals(PAYLOAD, backBytes.remaining())
        backBytes.freeIfNeeded()
    }

    private suspend fun closeAndAssertEveryReadBufferFreed(
        client: CoreClient,
        factory: TrackingFactory,
    ) {
        client.connection.close(QuicError.NoError)
        assertTrue(factory.handedOut().isNotEmpty(), "no read took a buffer from the factory")
        val unfreed = factory.handedOut().filterNot { (it as CloseableBuffer).isFreed }
        assertTrue(unfreed.isEmpty(), "${unfreed.size} of ${factory.handedOut().size} read buffers were never freed")
    }

    /** The waiter parked as the reader of [stream], read inside the connection after every work queued before. */
    private fun readerOf(
        client: CoreClient,
        stream: QuicStreamId,
    ): Any = askReader(client, stream).get(10, TimeUnit.SECONDS)

    /** Queues the question without waiting, for a caller that runs on the loop. */
    private fun askReader(
        client: CoreClient,
        stream: QuicStreamId,
    ): CompletableFuture<Any> {
        val probe = ReaderProbe(stream)
        client.conn.submit(probe, CallerPlace.HandToLoop)
        return probe.reader
    }

    private class ReaderProbe(
        private val stream: QuicStreamId,
    ) : ConnWork() {
        val reader = CompletableFuture<Any>()

        override fun run(inside: Inside) {
            reader.complete(inside.streams.entry(stream).reader)
        }

        override fun gone(end: ConnEnd) {
            reader.complete(end)
        }
    }

    private fun withTrackedClient(body: suspend (CoreClient, TrackingFactory) -> Unit) =
        recordedBlocking {
            skipOnMissingNativeLib(ReadCancellationTests::class) {
                withEchoServer { port ->
                    val factory = TrackingFactory(BufferFactory.deterministic())
                    body(connectCore(port, factory = factory), factory)
                }
            }
        }

    private fun payload(): PlatformBuffer =
        BufferFactory.deterministic().allocate(PAYLOAD.bytes).apply {
            repeat(PAYLOAD) { writeByte(it.toByte()) }
            resetForRead()
        }

    /** Keeps every buffer it hands a read, so each can be asked whether it was freed; the connection's own are not kept. */
    private class TrackingFactory(
        private val delegate: BufferFactory,
    ) : BufferFactory {
        private val buffers: MutableList<PlatformBuffer> = Collections.synchronizedList(mutableListOf())

        fun handedOut(): List<PlatformBuffer> = synchronized(buffers) { buffers.toList() }

        override val allocatesNativeMemory: Boolean get() = delegate.allocatesNativeMemory

        override fun allocate(
            size: ByteCount,
            byteOrder: ByteOrder,
        ): PlatformBuffer =
            delegate.allocate(size, byteOrder).also {
                if (Throwable().stackTrace.any { frame -> frame.className == READ_OP }) buffers += it
            }

        override fun wrap(
            array: ByteArray,
            byteOrder: ByteOrder,
        ): PlatformBuffer = delegate.wrap(array, byteOrder)
    }

    /** A caller's dispatcher whose tasks wait until the test runs them. */
    private class HeldDispatcher : CoroutineDispatcher() {
        private val tasks = LinkedBlockingQueue<Runnable>()

        override fun dispatch(
            context: CoroutineContext,
            block: Runnable,
        ) = tasks.put(block)

        /** How many tasks wait. */
        fun queued(): Int = tasks.size

        /** Runs tasks, as they come, until [done] has completed; null when it had not within [within]. */
        fun runUntil(
            done: CompletableDeferred<*>,
            within: Duration,
        ): Unit? {
            val end = System.nanoTime() + within.inWholeNanoseconds
            while (!done.isCompleted) {
                if (System.nanoTime() > end) return null
                tasks.poll(20, TimeUnit.MILLISECONDS)?.run()
            }
            return Unit
        }

        /** The next task, without running it; null when none came within [within]. */
        fun next(within: Duration): Runnable? = tasks.poll(within.inWholeMilliseconds, TimeUnit.MILLISECONDS)

        /** Runs tasks until none is queued. */
        fun runAll() {
            while (true) (tasks.poll() ?: return).run()
        }
    }

    private companion object {
        const val PAYLOAD = 64
        val READ_OP: String = ReadOp::class.java.name
    }
}
