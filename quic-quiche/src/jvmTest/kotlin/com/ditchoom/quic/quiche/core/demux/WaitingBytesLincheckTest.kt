package com.ditchoom.quic.quiche.core.demux

import com.ditchoom.io.loop.Counter
import com.ditchoom.quic.quiche.caughtSaying
import com.ditchoom.quic.quiche.shortModel
import org.jetbrains.lincheck.datastructures.Operation
import org.jetbrains.lincheck.datastructures.Validate
import java.util.concurrent.atomic.AtomicLong
import kotlin.test.Test

/**
 * Datagrams come for a connection that waits to be accepted while an accept takes it and it ends, over the real [WaitingBytes]. In every order
 * nothing of it is left in the count of all connections: what stays would keep the server's bound used up for good.
 *
 * [TakesWhatItSawModel] is the control: a count that takes off what it saw a step before. It must fail.
 */
abstract class WaitingBytesModel {
    protected abstract fun arrive(bytes: Int)

    protected abstract fun over()

    protected abstract fun all(): Long

    @Operation(nonParallelGroup = "loop")
    fun aDatagramComes() = arrive(5)

    @Operation
    fun itIsAcceptedOrEnds() = over()

    @Validate
    fun nothingOfItIsCounted() = check(all() == 0L) { "${all()} bytes stay counted" }
}

class RealWaitingBytesModel : WaitingBytesModel() {
    private val counter = Counter()
    private val waiting = WaitingBytes(counter).also { it.begins() }

    override fun arrive(bytes: Int) = waiting.arrived(bytes)

    override fun over() = waiting.over()

    override fun all(): Long = counter.value()
}

class TakesWhatItSawModel : WaitingBytesModel() {
    private val counter = Counter()
    private val mine = AtomicLong()

    override fun arrive(bytes: Int) {
        if (mine.get() < 0) return
        mine.addAndGet(bytes.toLong())
        counter.add(bytes)
    }

    override fun over() {
        val seen = mine.get()
        if (seen < 0) return
        mine.set(-1)
        counter.add(-seen)
    }

    override fun all(): Long = counter.value()
}

private fun options() =
    shortModel().addCustomScenario {
        parallel {
            thread {
                actor(WaitingBytesModel::aDatagramComes)
                actor(WaitingBytesModel::aDatagramComes)
            }
            thread { actor(WaitingBytesModel::itIsAcceptedOrEnds) }
            thread { actor(WaitingBytesModel::itIsAcceptedOrEnds) }
        }
    }

class WaitingBytesLincheckTest {
    @Test
    fun nothingOfAConnectionThatWaitsNoMoreIsCounted() = options().check(RealWaitingBytesModel::class.java)
}

class TakesWhatItSawLincheckTest {
    @Test
    fun aCountThatTakesOffWhatItSawIsCaught() = caughtSaying("bytes stay counted") { options().check(TakesWhatItSawModel::class.java) }
}
