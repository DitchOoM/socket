package com.ditchoom.http.client

import org.jetbrains.lincheck.LincheckAssertionError
import org.jetbrains.lincheck.datastructures.ModelCheckingOptions
import org.jetbrains.lincheck.datastructures.Operation
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertFailsWith

/**
 * The pool's permits, model checked: tries, waits and gives from any thread are linearizable against the same permits
 * run sequentially. A permit lost or made twice, a waiter left behind a free permit, or a try that took a permit
 * handed to a waiter has no sequential order and fails.
 */
class PermitsModel {
    // Two free of 16: room for every give a scenario can make (at most 12) without passing the size.
    private val permits = Permits(16).also { p -> repeat(14) { p.tryAcquire() } }

    @Operation
    fun tryTake(): Boolean = permits.tryAcquire()

    @Operation
    suspend fun take() = permits.acquire()

    @Operation
    fun give() = permits.release()

    @Operation
    fun free(): Int = permits.available()
}

/** Control: a free count read and then written, so two racing takes can both take the last permit. */
class ReadThenWriteModel {
    private val count = AtomicInteger(2)

    @Operation
    fun tryTake(): Boolean {
        val c = count.get()
        if (c == 0) return false
        count.set(c - 1)
        return true
    }

    @Operation
    fun give() {
        count.incrementAndGet()
    }

    @Operation
    fun free(): Int = count.get()
}

private fun options() =
    ModelCheckingOptions()
        .iterations(60)
        .invocationsPerIteration(2_000)
        .threads(3)
        .actorsPerThread(3)
        .actorsBefore(2)
        .actorsAfter(1)

class PermitsLincheckTest {
    @Test
    fun thePermitsAreLinearizable() = options().check(PermitsModel::class.java)
}

class ReadThenWriteLincheckTest {
    @Test
    fun theControlTakesOnePermitTwiceAndIsCaught() {
        assertFailsWith<LincheckAssertionError> { options().check(ReadThenWriteModel::class.java) }
    }
}
