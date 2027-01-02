@file:OptIn(ExperimentalSansIoApi::class)

package com.ditchoom.udp

import com.ditchoom.buffer.bytes
import com.ditchoom.io.datagram.DatagramsTruncated
import com.ditchoom.sansio.Clock
import com.ditchoom.sansio.DrainStart
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.Nanos
import com.ditchoom.sansio.Observer
import com.ditchoom.sansio.Watch
import com.ditchoom.sansio.Where
import com.ditchoom.transport.datagram.CutDatagrams
import org.jetbrains.lincheck.LincheckAssertionError
import org.jetbrains.lincheck.datastructures.ModelCheckingOptions
import org.jetbrains.lincheck.datastructures.Operation
import org.jetbrains.lincheck.datastructures.Validate
import org.jetbrains.lincheck.datastructures.forClasses
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertFailsWith

/**
 * Two threads drop a datagram that did not fit while the channel closes, over the real [CutDatagrams]. In every order the facts add up to what
 * was dropped before the close asked, and never to more than was dropped.
 *
 * [TellsAndForgetsModel] is the control: a count that is told and set back in two steps. It must fail.
 */
abstract class CutDatagramsModel {
    protected val told = AtomicLong()
    private val dropped = AtomicInteger()

    protected abstract fun dropOne()

    protected abstract fun tellRest()

    @Operation
    fun oneDoesNotFit() {
        dropOne()
        dropped.incrementAndGet()
    }

    @Operation
    fun theRestIsTold() = tellRest()

    @Validate
    fun eachIsToldOnce() {
        tellRest()
        check(told.get() == dropped.get().toLong()) { "${dropped.get()} were dropped, ${told.get()} told" }
    }
}

class RealCutDatagramsModel : CutDatagramsModel() {
    private object StillClock : Clock {
        override fun now(): Nanos = Nanos(0)

        override suspend fun sleepUntil(time: Nanos) = Unit
    }

    private val cut = CutDatagrams(1_500.bytes)

    init {
        val watch = Watch.of(Observer { if (it is DatagramsTruncated) told.addAndGet(it.count) }, DrainStart { it.drain() })
        cut.tellTo(watch, Where.Link("udp"), StillClock)
    }

    override fun dropOne() = cut.drop()

    override fun tellRest() = cut.tellRest()
}

class TellsAndForgetsModel : CutDatagramsModel() {
    private val untold = AtomicLong()

    override fun dropOne() {
        untold.incrementAndGet()
    }

    override fun tellRest() {
        told.addAndGet(untold.get())
        untold.set(0)
    }
}

private fun options() =
    ModelCheckingOptions()
        .iterations(0)
        .invocationsPerIteration(3_000)
        // The observer's own lane has a model check of its own; the loop that makes its ring reads as a spin here.
        .addGuarantee(forClasses { it.startsWith("com.ditchoom.sansio.") }.allMethods().ignore())
        .addCustomScenario {
            parallel {
                thread { actor(CutDatagramsModel::oneDoesNotFit) }
                thread { actor(CutDatagramsModel::oneDoesNotFit) }
                thread { actor(CutDatagramsModel::theRestIsTold) }
            }
        }

class CutDatagramsLincheckTest {
    @Test
    fun everyDroppedDatagramIsToldOnce() = options().check(RealCutDatagramsModel::class.java)
}

class TellsAndForgetsLincheckTest {
    @Test
    fun aCountToldAndSetBackInTwoStepsIsCaught() {
        val found = assertFailsWith<LincheckAssertionError> { options().check(TellsAndForgetsModel::class.java) }
        assertContains(found.stackTraceToString(), "were dropped")
    }
}
