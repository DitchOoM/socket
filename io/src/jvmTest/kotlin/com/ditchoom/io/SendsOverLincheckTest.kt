@file:OptIn(InternalIoApi::class)

package com.ditchoom.io

import com.ditchoom.io.message.SendsOver
import org.jetbrains.lincheck.LincheckAssertionError
import org.jetbrains.lincheck.datastructures.ModelCheckingOptions
import org.jetbrains.lincheck.datastructures.Operation
import org.jetbrains.lincheck.datastructures.Validate
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertFailsWith

/**
 * Two callers ask to hear of the end of a link's sending while it ends, told twice even, over the real [SendsOver]. In every order each hears
 * of it once.
 *
 * [ListsAfterALookModel] is the control: an end that is looked for before the caller is listed. It must fail.
 */
abstract class SendsOverModel {
    protected val heard = AtomicInteger()
    private val asked = AtomicInteger()

    protected abstract fun ask()

    protected abstract fun end()

    @Operation
    fun oneAsks() {
        asked.incrementAndGet()
        ask()
    }

    @Operation
    fun itEnds() = end()

    @Validate
    fun eachHeardOnce() {
        end()
        check(heard.get() == asked.get()) { "${asked.get()} asked, ${heard.get()} were told" }
    }
}

class RealSendsOverModel : SendsOverModel() {
    private val over = SendsOver()

    override fun ask() = over.whenOver { heard.incrementAndGet() }

    override fun end() = over.tell()
}

class ListsAfterALookModel : SendsOverModel() {
    private val over = AtomicInteger()
    private val listed = AtomicInteger()

    override fun ask() {
        if (over.get() != 0) heard.incrementAndGet() else listed.incrementAndGet()
    }

    override fun end() {
        if (over.getAndSet(1) == 0) heard.addAndGet(listed.get())
    }
}

private fun options() =
    ModelCheckingOptions()
        .iterations(0)
        .invocationsPerIteration(3_000)
        .addCustomScenario {
            parallel {
                thread {
                    actor(SendsOverModel::oneAsks)
                    actor(SendsOverModel::oneAsks)
                }
                thread { actor(SendsOverModel::oneAsks) }
                thread { actor(SendsOverModel::itEnds) }
            }
        }

class SendsOverLincheckTest {
    @Test
    fun whoeverAsksHearsOfTheEndOnce() = options().check(RealSendsOverModel::class.java)
}

class ListsAfterALookLincheckTest {
    @Test
    fun aCallerListedAfterTheEndIsCaught() {
        val found = assertFailsWith<LincheckAssertionError> { options().check(ListsAfterALookModel::class.java) }
        assertContains(found.stackTraceToString(), "were told")
    }
}
