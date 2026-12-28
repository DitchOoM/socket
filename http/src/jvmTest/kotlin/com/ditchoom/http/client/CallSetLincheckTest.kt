package com.ditchoom.http.client

import org.jetbrains.lincheck.LincheckAssertionError
import org.jetbrains.lincheck.datastructures.IntGen
import org.jetbrains.lincheck.datastructures.ModelCheckingOptions
import org.jetbrains.lincheck.datastructures.Operation
import org.jetbrains.lincheck.datastructures.Param
import java.util.concurrent.atomic.AtomicReference
import kotlin.test.Test
import kotlin.test.assertFailsWith

/**
 * The calls that wait for a connection, put into the real [CallSet] and taken out on their own threads while a closing client lists them:
 * linearizable, so a call that waits is in the list, one that no longer does is not, and none is lost by another's coming or going.
 *
 * [WritesOverModel] is the control: an add that writes over what came meanwhile. It must fail.
 */
@Param(name = "call", gen = IntGen::class, conf = "1:2")
internal class CallSetModel {
    private val calls = CallSet()

    @Operation
    fun waits(
        @Param(name = "call") call: Int,
    ) = calls.add(call.toLong())

    @Operation
    fun leaves(
        @Param(name = "call") call: Int,
    ) = calls.remove(call.toLong())

    @Operation
    fun listed(): List<Long> = calls.snapshot().sorted()
}

@Param(name = "call", gen = IntGen::class, conf = "1:2")
internal class WritesOverModel {
    private val calls = AtomicReference<List<Long>>(emptyList())

    @Operation
    fun waits(
        @Param(name = "call") call: Int,
    ) = calls.set(calls.get() + call.toLong())

    @Operation
    fun listed(): List<Long> = calls.get().sorted()
}

private fun options() =
    ModelCheckingOptions()
        .threads(3)
        .actorsPerThread(2)
        .actorsBefore(1)
        .actorsAfter(1)
        .iterations(20)
        .invocationsPerIteration(500)

class CallSetLincheckTest {
    @Test
    fun noCallIsLostAndNoneIsLeft() = options().check(CallSetModel::class.java)
}

class WritesOverLincheckTest {
    @Test
    fun anAddThatWritesOverAnotherIsCaught() {
        assertFailsWith<LincheckAssertionError> { options().check(WritesOverModel::class.java) }.let { }
    }
}
