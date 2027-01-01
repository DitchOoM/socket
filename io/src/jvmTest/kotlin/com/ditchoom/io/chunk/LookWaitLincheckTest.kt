@file:OptIn(com.ditchoom.io.InternalIoApi::class, ExperimentalSansIoApi::class)

package com.ditchoom.io.chunk

import com.ditchoom.io.pipe.LookWait
import com.ditchoom.io.pipe.PieceInbox
import com.ditchoom.outcome.End
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.testkit.VirtualClock
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import org.jetbrains.lincheck.LincheckAssertionError
import org.jetbrains.lincheck.datastructures.ModelCheckingOptions
import org.jetbrains.lincheck.datastructures.Operation
import org.jetbrains.lincheck.datastructures.Validate
import java.util.concurrent.atomic.AtomicInteger
import kotlin.coroutines.Continuation
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.startCoroutine
import kotlin.test.Test
import kotlin.test.assertFailsWith

/** A reader that waits on a [LookWait], a lane that tells it the end, and whoever cancels it: it is resumed once, whatever comes first. */
abstract class OneWait {
    internal val waits = LookWait()
    internal val inbox = PieceInbox(VirtualClock(), waits)
    private val job = Job()
    private val resumed = AtomicInteger(0)
    private val news = AtomicInteger(0)
    private val waiting = AtomicInteger(0)

    protected abstract suspend fun look(): Any

    fun reads() {
        val look: suspend () -> Any = { look() }
        look.startCoroutine(
            object : Continuation<Any> {
                override val context: CoroutineContext get() = job

                override fun resumeWith(result: Result<Any>) {
                    result.exceptionOrNull()?.let { if (it !is CancellationException) throw it }
                    resumed.incrementAndGet()
                }
            },
        )
        waiting.set(1)
    }

    fun ends() {
        inbox.ended(End.PeerFinished)
        news.incrementAndGet()
    }

    fun cancels() {
        job.cancel()
        news.incrementAndGet()
    }

    /** When all is done, a reader with something to see is not asleep, and was woken once. */
    fun settled() {
        val times = resumed.get()
        check(times <= 1) { "resumed $times times" }
        check(waiting.get() == 0 || news.get() == 0 || times == 1) { "asleep with news" }
    }
}

class LookWaitModel : OneWait() {
    override suspend fun look(): Any = waits.await(inbox)

    @Operation(runOnce = true)
    fun read() = reads()

    @Operation(runOnce = true)
    fun end() = ends()

    @Operation(runOnce = true)
    fun cancel() = cancels()

    @Validate
    fun settles() = settled()
}

/** Control: looks for news before it can be woken, and not after. */
class LooksTooEarlyModel : OneWait() {
    private val blind = PieceInbox(VirtualClock(), LookWait())

    override suspend fun look(): Any = if (inbox.peer() is PieceInbox.Peer.Over) NotNow else waits.await(blind)

    @Operation(runOnce = true)
    fun read() = reads()

    @Operation(runOnce = true)
    fun end() = ends()

    @Validate
    fun settles() = settled()
}

/** A reader that waits twice, with news there each time, and two threads that wake it: a wait that is over is never taken for the next one. */
class WaitsTwiceModel {
    private val waits = LookWait()
    private val inbox = PieceInbox(VirtualClock()).also { it.ended(End.PeerFinished) }
    private val job = Job()
    private val counted = AtomicInteger(0)
    private val twice = AtomicInteger(0)

    @Operation(runOnce = true)
    fun read() {
        val reader: suspend () -> Unit = {
            var count = 0
            while (count < 2) {
                waits.await(inbox).let { }
                count++
                // The local is behind when the reader ran on from a wait that was over.
                if (!counted.compareAndSet(count - 1, count)) twice.incrementAndGet()
            }
        }
        reader.startCoroutine(
            object : Continuation<Unit> {
                override val context: CoroutineContext get() = job

                override fun resumeWith(result: Result<Unit>) = result.getOrThrow()
            },
        )
    }

    @Operation(runOnce = true)
    fun wake() = waits.wake()

    @Operation(runOnce = true)
    fun wakeToo() = waits.wake()

    @Validate
    fun countsEachOnce() = check(twice.get() == 0) { "a wait that was over was taken for the next one" }
}

private fun options() =
    ModelCheckingOptions()
        .iterations(20)
        .invocationsPerIteration(3_000)
        .actorsPerThread(1)
        .actorsBefore(0)
        .actorsAfter(0)

class LookWaitLincheckTest {
    @Test
    fun aReaderIsWokenOnceAndNeverSleepsThroughNews() = options().threads(3).check(LookWaitModel::class.java)
}

class WaitsTwiceLincheckTest {
    @Test
    fun aWaitThatIsOverIsNotTakenForTheNext() = options().threads(3).check(WaitsTwiceModel::class.java)
}

class LooksTooEarlyLincheckTest {
    @Test
    fun theControlSleepsThroughNewsAndIsCaught() {
        assertFailsWith<LincheckAssertionError> { options().threads(2).check(LooksTooEarlyModel::class.java) }.let { }
    }
}
