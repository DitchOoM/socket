package com.ditchoom.quic.quiche.trace

import com.ditchoom.quic.quiche.caughtSaying
import com.ditchoom.quic.quiche.shortModel
import com.ditchoom.trace.TraceEvent
import com.ditchoom.trace.TraceSink
import org.jetbrains.lincheck.datastructures.Operation
import org.jetbrains.lincheck.datastructures.Validate
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.test.Test

/**
 * Two threads lose events while the sink's own thread tells it how many are missing, and the sink throws the first word back, over the real
 * [Losses]. In every order the numbers it was told add up to the events that were lost.
 *
 * [ForgetsWhatCameMeanwhileModel] is the control: a count set back to nothing once it was told. It must fail.
 */
abstract class LossesModel {
    protected val told = AtomicLong()
    private val lost = AtomicInteger()

    protected abstract fun lose(count: Long)

    protected abstract fun tell()

    @Operation
    fun twoAreLost() {
        lose(2)
        lost.addAndGet(2)
    }

    @Operation(nonParallelGroup = "sink")
    fun theSinkIsTold() = tell()

    @Validate
    fun whatWasToldIsWhatWasLost() {
        // Once more for a word that was thrown back, and once for what came after it.
        tell()
        tell()
        check(told.get() == lost.get().toLong()) { "${lost.get()} were lost, the sink was told of ${told.get()}" }
    }
}

class RealLossesModel : LossesModel() {
    private val losses = Losses()
    private val words = AtomicInteger()
    private val sink =
        TraceSink { event ->
            check(words.getAndIncrement() != 0) { "the app's sink threw" }
            told.addAndGet((event as TraceEvent.Drop).message.substringBefore(' ').toLong())
        }

    override fun lose(count: Long) = losses.add(1, count).let { }

    override fun tell() = losses.tell(sink)
}

class ForgetsWhatCameMeanwhileModel : LossesModel() {
    private val untold = AtomicLong()

    override fun lose(count: Long) = untold.addAndGet(count).let { }

    override fun tell() {
        told.addAndGet(untold.get())
        untold.set(0)
    }
}

private fun options() =
    shortModel().addCustomScenario {
        parallel {
            thread { actor(LossesModel::twoAreLost) }
            thread { actor(LossesModel::twoAreLost) }
            thread {
                actor(LossesModel::theSinkIsTold)
                actor(LossesModel::theSinkIsTold)
            }
        }
    }

class LossesLincheckTest {
    @Test
    fun theSinkIsToldOfEveryEventItDidNotGet() = options().check(RealLossesModel::class.java)
}

class ForgetsWhatCameMeanwhileLincheckTest {
    @Test
    fun aCountSetBackAfterItWasToldIsCaught() =
        caughtSaying("4 were lost, the sink was told of 2") { options().check(ForgetsWhatCameMeanwhileModel::class.java) }
}
