package com.ditchoom.udp

import com.ditchoom.transport.datagram.close
import org.jetbrains.lincheck.LincheckAssertionError
import org.jetbrains.lincheck.datastructures.ModelCheckingOptions
import org.jetbrains.lincheck.datastructures.Operation
import org.jetbrains.lincheck.datastructures.Validate
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertFailsWith

/**
 * A socket's calls come and go while two threads close it, each in one of the two ways, over the real [LastOutHandoff]. In every order the
 * socket is released once, with nobody inside, and nobody gets in after that.
 *
 * [LooksForTheOthersModel] is the control: a close that marks the socket and then looks whether somebody is inside. It must fail.
 */
abstract class LastOutHandoffModel {
    private val inside = AtomicInteger()
    private val released = AtomicInteger()
    private val wrong = AtomicInteger()

    protected abstract fun enter(): Boolean

    /** Whether whoever leaves is the last one of a closed socket. */
    protected abstract fun exit(): Boolean

    /** Whether the closer releases it. */
    protected abstract fun close(): Boolean

    protected abstract fun closeInOneStep(): Boolean

    private fun release() {
        if (inside.get() != 0) wrong.incrementAndGet()
        released.incrementAndGet()
    }

    @Operation
    fun aCall() {
        if (!enter()) return
        inside.incrementAndGet()
        if (released.get() != 0) wrong.incrementAndGet()
        inside.decrementAndGet()
        if (exit()) release()
    }

    @Operation
    fun aClose() {
        if (close()) release()
    }

    @Operation
    fun aCloseInOneStep() {
        if (closeInOneStep()) release()
    }

    @Validate
    fun itIsReleasedOnceWithNobodyInside() {
        check(released.get() == 1) { "released ${released.get()} times" }
        check(wrong.get() == 0) { "released with a call inside" }
    }
}

class RealLastOutHandoffModel : LastOutHandoffModel() {
    private val calls = LastOutHandoff()

    override fun enter(): Boolean = calls.enter() is LastOutHandoff.Admission.Admitted

    override fun exit(): Boolean = calls.exit() is LastOutHandoff.Departure.LastOut

    override fun close(): Boolean = calls.close() is LastOutHandoff.Closing.Admitted && exit()

    override fun closeInOneStep(): Boolean = calls.closeAndExit() == LastOutHandoff.Shut.LastOut
}

class LooksForTheOthersModel : LastOutHandoffModel() {
    private val closed = AtomicInteger()
    private val count = AtomicInteger()

    override fun enter(): Boolean {
        if (closed.get() != 0) return false
        count.incrementAndGet()
        return true
    }

    override fun exit(): Boolean = count.decrementAndGet() == 0 && closed.get() != 0

    override fun close(): Boolean = closed.getAndSet(1) == 0 && count.get() == 0

    override fun closeInOneStep(): Boolean = close()
}

private fun options() =
    ModelCheckingOptions()
        .iterations(0)
        .invocationsPerIteration(4_000)
        .addCustomScenario {
            parallel {
                thread {
                    actor(LastOutHandoffModel::aCall)
                    actor(LastOutHandoffModel::aCall)
                }
                thread { actor(LastOutHandoffModel::aClose) }
                thread { actor(LastOutHandoffModel::aCloseInOneStep) }
            }
        }

class LastOutHandoffLincheckTest {
    @Test
    fun aSocketIsReleasedOnceByTheLastOneOut() = options().check(RealLastOutHandoffModel::class.java)
}

class LooksForTheOthersLincheckTest {
    @Test
    fun aCloseThatMarksAndThenLooksIsCaught() {
        val found = assertFailsWith<LincheckAssertionError> { options().check(LooksForTheOthersModel::class.java) }
        assertContains(found.stackTraceToString(), "released")
    }
}
