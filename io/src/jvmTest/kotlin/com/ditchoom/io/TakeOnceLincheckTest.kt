package com.ditchoom.io

import org.jetbrains.lincheck.LincheckAssertionError
import org.jetbrains.lincheck.datastructures.ModelCheckingOptions
import org.jetbrains.lincheck.datastructures.Operation
import org.jetbrains.lincheck.datastructures.Validate
import java.util.concurrent.atomic.AtomicInteger
import kotlin.coroutines.Continuation
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.coroutines.startCoroutine
import kotlin.test.Test
import kotlin.test.assertFailsWith

/** A thing given to its takers and droppers, two of each: the audit is that it went to exactly one of them. */
internal open class TakeOnceModel {
    private val got = AtomicInteger(0)
    protected val released = AtomicInteger(0)
    private val asked = AtomicInteger(0)
    private val once: TakeOnce<TakeOnceModel> = takeOnce(this) { released.incrementAndGet().let { } }

    protected open fun taken(): Boolean = once.take({ true }, { false }, { false })

    protected open suspend fun dropped() = once.drop()

    @Operation
    fun take() {
        if (taken()) got.incrementAndGet()
        asked.incrementAndGet()
    }

    @Operation
    fun drop() {
        // The release does not suspend here, so the drop is over when this returns.
        suspend { dropped() }.startCoroutine(Continuation(EmptyCoroutineContext) { it.getOrThrow() })
        asked.incrementAndGet()
    }

    @Validate
    fun validate() {
        if (asked.get() == 0) return
        check(got.get() + released.get() == 1) { "taken ${got.get()} times, released ${released.get()} times" }
    }
}

/** Control: looks, then writes, with nothing between them. */
internal class LookThenTakeModel : TakeOnceModel() {
    @Volatile
    private var here = true

    override suspend fun dropped() {
        if (!here) return
        here = false
        released.incrementAndGet()
    }

    override fun taken(): Boolean {
        if (!here) return false
        here = false
        return true
    }
}

private fun takeOptions(): ModelCheckingOptions =
    ModelCheckingOptions()
        .iterations(0)
        .invocationsPerIteration(5000)
        .addCustomScenario {
            parallel {
                thread {
                    actor(TakeOnceModel::take)
                    actor(TakeOnceModel::drop)
                }
                thread {
                    actor(TakeOnceModel::drop)
                    actor(TakeOnceModel::take)
                }
            }
        }

class TakeOnceLincheckTest {
    @Test
    fun itGoesToOneOfThem() {
        takeOptions().check(TakeOnceModel::class.java)
    }

    @Test
    fun aLookAndThenAWriteGivesItTwice() {
        assertFailsWith<LincheckAssertionError> { takeOptions().check(LookThenTakeModel::class.java) }
    }
}
