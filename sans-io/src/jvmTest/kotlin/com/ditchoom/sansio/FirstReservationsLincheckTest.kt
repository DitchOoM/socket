package com.ditchoom.sansio

import com.ditchoom.buffer.ByteCount
import com.ditchoom.buffer.bytes
import com.ditchoom.outcome.End
import com.ditchoom.outcome.Failure
import org.jetbrains.lincheck.LincheckAssertionError
import org.jetbrains.lincheck.datastructures.ModelCheckingOptions
import org.jetbrains.lincheck.datastructures.Operation
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.Volatile
import kotlin.test.Test
import kotlin.test.assertFailsWith

/**
 * The first reservations of a session race: they make the table's places and everything counted of them, so both must count in the same
 * ones. The bound takes the bytes of one operation and not of two; a caller that counted in places another's replaced would be let past it.
 *
 * [MadeTwice] is the control: places made by a look and a plain store. It MUST fail.
 */
abstract class FirstReservationsModel {
    protected class Holding : Op() {
        override val sendBytes: ByteCount get() = BYTES.bytes

        override fun save(into: CallBuilder) = Unit

        override fun run(now: Nanos) = Unit

        override fun settled(outcome: OpResult) = Unit

        override fun ended(end: Failure) = Unit
    }

    /** Another caller's reservation, whole: its answer. */
    @Operation
    abstract fun reserve(): String

    /** What anyone sees of the counts, at any time: also before the first reservation. */
    @Operation
    abstract fun counts(): String

    /** The session ends: what is held is given up, and what comes after is refused. */
    @Operation(nonParallelGroup = "lane")
    abstract fun sweep(): String

    protected companion object {
        const val BYTES = 6
        const val BOUND = 10L
    }
}

class FirstReservationsAsBuilt : FirstReservationsModel() {
    private val table = InFlightTable(max = 4, pause = Interleave.None, maxWaitingBytes = BOUND)

    override fun reserve(): String =
        when (table.reserve(Holding())) {
            InFlightTable.FULL -> "full"
            InFlightTable.ENDED -> "ended"
            else -> "reserved"
        }

    override fun counts(): String = "${table.waitingBytes}"

    override fun sweep(): String {
        table.sweep(End.WeFinished, Nanos(0))
        return "swept"
    }
}

class MadeTwice : FirstReservationsModel() {
    private class Places {
        val waiting = AtomicInteger(0)
    }

    private sealed interface Made {
        object Not : Made

        class Yes(
            val places: Places,
        ) : Made
    }

    @Volatile
    private var made: Made = Made.Not

    override fun reserve(): String {
        val seen = made
        val places = if (seen is Made.Yes) seen.places else Places().also { made = Made.Yes(it) }
        while (true) {
            val now = places.waiting.get()
            if (now > 0 && BYTES > BOUND - now) return "full"
            if (places.waiting.compareAndSet(now, now + BYTES)) return "reserved"
        }
    }

    override fun counts(): String =
        when (val seen = made) {
            is Made.Yes -> "${seen.places.waiting.get()}"
            Made.Not -> "0"
        }

    override fun sweep(): String = "swept"
}

class FirstReservationsLincheckTest {
    private fun options(): ModelCheckingOptions =
        ModelCheckingOptions()
            .iterations(0)
            .invocationsPerIteration(5_000)
            .addCustomScenario {
                parallel {
                    thread { actor(FirstReservationsModel::reserve) }
                    thread { actor(FirstReservationsModel::reserve) }
                    thread { actor(FirstReservationsModel::counts) }
                }
                post { actor(FirstReservationsModel::counts) }
            }

    @Test
    fun theFirstReservationsCountInTheSamePlaces() {
        options().check(FirstReservationsAsBuilt::class.java)
    }

    /** The end against the first reservation: whichever comes first, nothing stays counted. */
    @Test
    fun anEndAgainstTheFirstReservationLeavesNothingCounted() {
        ModelCheckingOptions()
            .iterations(0)
            .invocationsPerIteration(5_000)
            .addCustomScenario {
                parallel {
                    thread { actor(FirstReservationsModel::reserve) }
                    thread { actor(FirstReservationsModel::sweep) }
                }
                post { actor(FirstReservationsModel::counts) }
            }.check(FirstReservationsAsBuilt::class.java)
    }

    @Test
    fun theControlLetsTwoPastTheBoundAndIsFound() {
        assertFailsWith<LincheckAssertionError> { options().check(MadeTwice::class.java) }.let { }
    }
}
