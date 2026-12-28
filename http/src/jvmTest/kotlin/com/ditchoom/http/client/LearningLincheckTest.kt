package com.ditchoom.http.client

import org.jetbrains.lincheck.LincheckAssertionError
import org.jetbrains.lincheck.datastructures.ModelCheckingOptions
import org.jetbrains.lincheck.datastructures.Operation
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertFailsWith

/**
 * What the connections of an origin teach at once, over the real [Learning]: a server's demand for HTTP/1.1 is not taken back by a handshake
 * that ends later nor by a look that found no connection. What a handshake picked is a hint that any look may forget, so its answer is
 * looked at only where a demand came before.
 *
 * [ForgetsTheDemandModel] is the control: a look that clears what it read a moment ago. It must fail.
 */
internal class LearningModel {
    private val learning = Learning()
    private val said = AtomicBoolean()

    @Operation
    fun picksHttp11() = learning.picksHttp11()

    @Operation
    fun demandsHttp11() {
        learning.demandsHttp11()
        said.set(true)
    }

    @Operation
    fun wantsHttp11() = learning.wantsHttp11()

    /** Whether a look says no to a demand that came before it. */
    @Operation
    fun forgetsADemand(): Boolean {
        val demanded = said.get()
        return !learning.speaksHttp11 { false } && demanded
    }
}

internal class ForgetsTheDemandModel {
    private val learned = AtomicInteger()
    private val said = AtomicBoolean()

    @Operation
    fun picksHttp11() = learned.compareAndSet(0, 1).let { }

    @Operation
    fun demandsHttp11() {
        learned.set(2)
        said.set(true)
    }

    @Operation
    fun forgetsADemand(): Boolean {
        val demanded = said.get()
        if (learned.get() == 1) learned.set(0)
        return learned.get() != 2 && demanded
    }

    @Operation
    fun wantsHttp11() = learned.get() == 2
}

private fun options() =
    ModelCheckingOptions()
        .threads(3)
        .actorsPerThread(2)
        .actorsBefore(1)
        .actorsAfter(1)
        .iterations(30)
        .invocationsPerIteration(500)

class LearningLincheckTest {
    @Test
    fun aDemandIsNotTakenBack() = options().check(LearningModel::class.java)
}

class ForgetsTheDemandLincheckTest {
    @Test
    fun aLookThatForgetsADemandIsCaught() {
        assertFailsWith<LincheckAssertionError> { options().check(ForgetsTheDemandModel::class.java) }.let { }
    }
}
