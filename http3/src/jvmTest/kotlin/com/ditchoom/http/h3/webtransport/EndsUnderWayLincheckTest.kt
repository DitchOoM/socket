package com.ditchoom.http.h3.webtransport

import org.jetbrains.lincheck.LincheckAssertionError
import org.jetbrains.lincheck.datastructures.ModelCheckingOptions
import org.jetbrains.lincheck.datastructures.Operation
import org.jetbrains.lincheck.datastructures.Validate
import java.util.concurrent.atomic.AtomicReference
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertFailsWith

/**
 * A stream of a session ends while the connection says that an earlier one arrived, over the real [EndsUnderWay]. In every order the session still
 * waits for the one that ends: a session that forgot it would tell the peer of its end with the stream's bytes on their way.
 *
 * [ReadThenWrittenModel] is the control: a list that is read, changed and stored. It must fail.
 */
abstract class EndsUnderWayModel {
    protected abstract fun ends(stream: String)

    protected abstract fun arrived(stream: String)

    protected abstract fun held(): List<String>

    @Operation(runOnce = true)
    fun aStreamEnds() = ends("ends")

    @Operation(runOnce = true)
    fun theEarlierOneArrived() = arrived("earlier")

    @Validate
    fun theOneThatEndsIsHeld() = check(held() == listOf("ends")) { "the session waits for ${held()}" }
}

class RealEndsUnderWayModel : EndsUnderWayModel() {
    private val ending = EndsUnderWay<String> { _, _ -> }.also { it.add("earlier") }

    override fun ends(stream: String) = ending.add(stream)

    override fun arrived(stream: String) = ending.remove(listOf(stream))

    override fun held(): List<String> = ending.all()
}

class ReadThenWrittenModel : EndsUnderWayModel() {
    private val ending = AtomicReference(listOf("earlier"))

    override fun ends(stream: String) = ending.set(ending.get() + stream)

    override fun arrived(stream: String) = ending.set(ending.get() - stream)

    override fun held(): List<String> = ending.get()
}

private fun options() =
    ModelCheckingOptions()
        .iterations(0)
        .invocationsPerIteration(3_000)
        .addCustomScenario {
            parallel {
                thread { actor(EndsUnderWayModel::aStreamEnds) }
                thread { actor(EndsUnderWayModel::theEarlierOneArrived) }
            }
        }

class EndsUnderWayLincheckTest {
    @Test
    fun aStreamThatEndsWhileAnotherArrivesIsWaitedFor() = options().check(RealEndsUnderWayModel::class.java)

    @Test
    fun aListReadAndThenWrittenIsCaught() {
        val found = assertFailsWith<LincheckAssertionError> { options().check(ReadThenWrittenModel::class.java) }
        assertContains(found.stackTraceToString(), "the session waits for")
    }

    /** However many streams a session has carried, it keeps few of those that arrived: the connection is asked as they grow. */
    @Test
    fun streamsThatArrivedAreLetGo() {
        val ending = EndsUnderWay<Int> { asked, arrived -> arrived(asked.toSet()) }
        repeat(10_000) {
            ending.add(it)
            check(ending.all().size < 33)
        }
    }
}
