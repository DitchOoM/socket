package com.ditchoom.transport.loop

import org.jetbrains.lincheck.LincheckAssertionError
import org.jetbrains.lincheck.datastructures.ModelCheckingOptions
import org.jetbrains.lincheck.datastructures.Operation
import kotlin.test.Test
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/**
 * [LatenessCell] model checked: the loop thread records fires and passes while any other thread reads. A read never
 * shows a latest lateness larger than the worst (the worst is written first and read last), a count of late fires
 * with no lateness behind it, or a pass running that has ended with nothing behind its start.
 *
 * [ReadsWithTheWrites] is the control: the same reader taking the words in the order the loop writes them. It MUST
 * fail; if it passes, this check no longer reaches a read that lands between the loop's writes.
 */
internal abstract class LatenessModel {
    private val cell = LatenessCell()

    /** Loop thread only: the next fire is later than the last. */
    private var step = 0L

    protected abstract val order: ReadOrder

    @Operation(nonParallelGroup = LOOP)
    fun fire() {
        step++
        // Lateness alternates up and down, so the latest is sometimes the worst and sometimes under it.
        val late = if (step % 2 == 1L) step * 10 else 1
        cell.fired(1_000 + late, 1_000)
    }

    @Operation(nonParallelGroup = LOOP)
    fun pass() {
        cell.passBegan(500)
        cell.fired(2_000 + 30, 2_000)
        cell.passEnded()
    }

    @Operation
    fun read(): Boolean {
        val l = cell.read(Nanos(10_000), order)
        return l.latest <= l.worst && (l.lateFires == 0L || l.worst.isPositive())
    }

    private companion object {
        const val LOOP = "loop"
    }
}

internal class LatenessReadsAgainstTheWrites : LatenessModel() {
    override val order = ReadOrder.AgainstTheWrites
}

internal class ReadsWithTheWrites : LatenessModel() {
    override val order = ReadOrder.WithTheWrites
}

private fun latenessOptions(): ModelCheckingOptions =
    ModelCheckingOptions()
        .iterations(0)
        .invocationsPerIteration(LincheckBudget.scaled(20_000))
        .addCustomScenario {
            parallel {
                thread {
                    actor(LatenessModel::fire)
                    actor(LatenessModel::fire)
                    actor(LatenessModel::pass)
                    actor(LatenessModel::fire)
                }
                thread {
                    actor(LatenessModel::read)
                    actor(LatenessModel::read)
                    actor(LatenessModel::read)
                }
            }
        }

class LatenessLincheckTest {
    @Test
    fun aReaderNeverSeesALatestLargerThanTheWorst() {
        latenessOptions().check(LatenessReadsAgainstTheWrites::class.java)
    }

    @Test
    fun aReaderTakingTheWordsInTheWritersOrderSeesALatestLargerThanTheWorst() {
        val failure = assertFailsWith<LincheckAssertionError> { latenessOptions().check(ReadsWithTheWrites::class.java) }
        println("CONTROL TRACE:\n${failure.message}")
        assertTrue(failure.message.orEmpty().isNotEmpty())
    }
}
