package com.ditchoom.http.h3.server

import org.jetbrains.lincheck.LincheckAssertionError
import org.jetbrains.lincheck.datastructures.ModelCheckingOptions
import org.jetbrains.lincheck.datastructures.Operation
import org.jetbrains.lincheck.datastructures.Validate
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicLong
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertFailsWith

/**
 * Requests arrive while a server says which one it takes no more, over the real [RequestIds]. In every order a request from the named one on was
 * not taken: its client sends it again elsewhere, and it would be done twice. One below it was.
 *
 * [ReadThenNamedModel] is the control: the largest id is read, and the first refused is written a step later. It must fail.
 */
abstract class RequestIdsModel {
    private val taken = ConcurrentLinkedQueue<Long>()
    private val refused = ConcurrentLinkedQueue<Long>()
    private val named = AtomicLong(Long.MAX_VALUE)

    protected abstract fun takes(id: Long): Boolean

    protected abstract fun goodbye(): Long

    private fun arrives(id: Long) = (if (takes(id)) taken else refused).add(id).let { }

    @Operation(runOnce = true)
    fun theFirstArrives() = arrives(0L)

    @Operation(runOnce = true)
    fun theSecondArrives() = arrives(4L)

    @Operation(runOnce = true)
    fun theServerSaysGoodbye() = named.set(goodbye())

    @Validate
    fun noRequestIsDoneTwice() {
        val first = named.get()
        check(taken.none { it >= first }) { "a request the goodbye names was taken: it names $first, and $taken were taken" }
        check(refused.none { it < first }) { "the goodbye names $first, and $refused were refused" }
    }
}

class RealRequestIdsModel : RequestIdsModel() {
    private val ids = RequestIds()

    override fun takes(id: Long): Boolean = ids.takes(id)

    override fun goodbye(): Long = ids.refuseTheRest()
}

class ReadThenNamedModel : RequestIdsModel() {
    private val largest = AtomicLong(-4L)
    private val first = AtomicLong(Long.MAX_VALUE)

    override fun takes(id: Long): Boolean {
        largest.accumulateAndGet(id, ::maxOf)
        return id < first.get()
    }

    override fun goodbye(): Long = (largest.get() + 4L).also(first::set)
}

private fun options() =
    ModelCheckingOptions()
        .iterations(0)
        .invocationsPerIteration(3_000)
        .addCustomScenario {
            parallel {
                thread { actor(RequestIdsModel::theFirstArrives) }
                thread { actor(RequestIdsModel::theSecondArrives) }
                thread { actor(RequestIdsModel::theServerSaysGoodbye) }
            }
        }

class RequestIdsLincheckTest {
    @Test
    fun aRequestTheGoodbyeNamesWasNotTaken() = options().check(RealRequestIdsModel::class.java)
}

class ReadThenNamedLincheckTest {
    @Test
    fun aGoodbyeNamedAStepLaterIsCaught() {
        val found = assertFailsWith<LincheckAssertionError> { options().check(ReadThenNamedModel::class.java) }
        assertContains(found.stackTraceToString(), "a request the goodbye names was taken")
    }
}
