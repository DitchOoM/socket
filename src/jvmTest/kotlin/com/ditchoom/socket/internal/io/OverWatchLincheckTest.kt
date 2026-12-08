package com.ditchoom.socket.internal.io

import com.ditchoom.buffer.ReadBuffer
import kotlinx.coroutines.CompletableDeferred
import org.jetbrains.lincheck.LincheckAssertionError
import org.jetbrains.lincheck.datastructures.ModelCheckingOptions
import org.jetbrains.lincheck.datastructures.Operation
import org.jetbrains.lincheck.datastructures.Validate
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlin.test.Test
import kotlin.test.assertFailsWith

/**
 * A cancelled caller waits for its write to be over ([PendingWrite.watchOver]) while the gather's completion ends it from
 * another thread. [Validate]: once both ran, the watcher is complete: the caller is never left waiting for a completion
 * that came before it looked, nor one that came while it was publishing.
 *
 * [LooksThenPublishesModel] is the control: it reads the state before publishing the watcher, as a check-then-act does. It
 * MUST fail.
 */
abstract class OverWatchModel {
    private val watched = AtomicReference<CompletableDeferred<Unit>?>(null)
    private val ended = AtomicBoolean()

    protected abstract fun watch(): CompletableDeferred<Unit>

    protected abstract fun end()

    @Operation(nonParallelGroup = "caller")
    fun callerWatches() {
        watched.set(watch())
    }

    @Operation(nonParallelGroup = "gather")
    fun gatherEnds() {
        end()
        ended.set(true)
    }

    @Validate
    fun theCallerIsNeverLeftWaiting() {
        val over = watched.get() ?: return
        if (ended.get()) check(over.isCompleted) { "the write was over and its watcher never told" }
    }
}

class OverWatchModelChecked : OverWatchModel() {
    private class Own : PendingWrite() {
        override val buffer: ReadBuffer = ReadBuffer.EMPTY_BUFFER

        override fun written() = Unit

        override fun failed(cause: Throwable) = Unit
    }

    private val write = Own().also { it.take() }

    override fun watch() = write.watchOver()

    override fun end() {
        write.complete()
    }
}

/** The control. */
class LooksThenPublishesModel : OverWatchModel() {
    private val done = AtomicBoolean()
    private val published = AtomicReference<CompletableDeferred<Unit>?>(null)

    override fun watch(): CompletableDeferred<Unit> {
        val over = CompletableDeferred<Unit>()
        if (done.get()) over.complete(Unit)
        published.set(over)
        return over
    }

    override fun end() {
        done.set(true)
        published.get()?.complete(Unit)
    }
}

private fun overWatchOptions(): ModelCheckingOptions =
    ModelCheckingOptions()
        .iterations(0)
        .invocationsPerIteration(10_000)
        .addCustomScenario {
            parallel {
                thread { actor(OverWatchModel::callerWatches) }
                thread { actor(OverWatchModel::gatherEnds) }
            }
        }

class OverWatchLincheckTest {
    @Test
    fun aCancelledCallerIsAlwaysToldItsWriteIsOver() {
        overWatchOptions().check(OverWatchModelChecked::class.java)
    }

    @Test
    fun aCallerThatLooksBeforeItPublishesIsLeftWaiting() {
        assertFailsWith<LincheckAssertionError> { overWatchOptions().check(LooksThenPublishesModel::class.java) }
    }
}
