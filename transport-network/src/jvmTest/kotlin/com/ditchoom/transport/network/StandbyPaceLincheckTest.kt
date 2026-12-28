@file:OptIn(ExperimentalSansIoApi::class)

package com.ditchoom.transport.network

import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.Nanos
import org.jetbrains.lincheck.LincheckAssertionError
import org.jetbrains.lincheck.datastructures.ModelCheckingOptions
import org.jetbrains.lincheck.datastructures.Operation
import java.util.concurrent.atomic.AtomicLong
import kotlin.test.Test
import kotlin.test.assertFailsWith
import kotlin.time.Duration.Companion.seconds

private fun at(seconds: Int) = Nanos(seconds.seconds.inWholeNanoseconds)

/**
 * Connections that give their claims back at the same moment, and one whose radio carried it, over the real [StandbyPace]: linearizable, so
 * claims made together count as one needless claim and not as two, and one that carried starts the pace over.
 *
 * [CountsEachModel] is the control: it reads the pause and writes the next one. It must fail.
 */
internal class StandbyPaceModel {
    private val pace = StandbyPace()

    @Operation
    fun firstWasNeedless() = pace.needless(at(0), at(30))

    @Operation
    fun secondWasNeedless() = pace.needless(at(1), at(30))

    @Operation
    fun carried() = pace.carried()

    /** A pause of one minute is over then, one of two is not. */
    @Operation
    fun aMinuteLater(): String = "${pace.lateClaim(at(60))} ${pace.lateClaim(at(100))}"
}

internal class CountsEachModel {
    private val pauses = AtomicLong(0)

    @Operation
    fun needless() = pauses.set(pauses.get() + 1)

    @Operation
    fun counted(): Long = pauses.get()
}

private fun options() =
    ModelCheckingOptions()
        .threads(3)
        .actorsPerThread(2)
        .actorsBefore(1)
        .actorsAfter(1)
        .iterations(20)
        .invocationsPerIteration(500)

class StandbyPaceLincheckTest {
    @Test
    fun claimsMadeTogetherCountOnce() = options().check(StandbyPaceModel::class.java)
}

class CountsEachLincheckTest {
    @Test
    fun aPauseThatIsReadAndWrittenIsCaught() {
        assertFailsWith<LincheckAssertionError> { options().check(CountsEachModel::class.java) }.let { }
    }
}
