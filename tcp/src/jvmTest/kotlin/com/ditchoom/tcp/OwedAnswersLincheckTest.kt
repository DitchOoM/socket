package com.ditchoom.tcp

import kotlinx.coroutines.CompletableDeferred
import org.jetbrains.lincheck.LincheckAssertionError
import org.jetbrains.lincheck.datastructures.ModelCheckingOptions
import org.jetbrains.lincheck.datastructures.Operation
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertFailsWith

/**
 * A read that waits for the engine's answers to leave ([OwedAnswers]) against the sender that empties the engine, in every order: the
 * wait always ends once the sender is through. [CheckedTooEarlyModel] is the control: it asks whether there is room before its
 * wait is known, and MUST lose the wake-up; if it passes, this check no longer reaches the race.
 */
abstract class OwedAnswersModel {
    protected abstract suspend fun awaitRoom()

    protected abstract fun noneLeft()

    @Operation(runOnce = true)
    suspend fun read() = awaitRoom()

    @Operation(runOnce = true)
    fun send() = noneLeft()
}

class OwedAnswersAsBuiltModel : OwedAnswersModel() {
    /** Full from the start. Filled in short loops: Lincheck takes a loop of [OwedAnswers.MOST] turns for one that never ends. */
    private val owed = OwedAnswers().apply { repeat(OwedAnswers.MOST / TURNS) { repeat(TURNS) { asked() } } }

    override suspend fun awaitRoom() = owed.awaitRoom()

    override fun noneLeft() = owed.noneLeft()

    private companion object {
        const val TURNS = 8
    }
}

class CheckedTooEarlyModel : OwedAnswersModel() {
    private val owed = AtomicInteger(OwedAnswers.MOST)

    @Volatile
    private var waiting = CompletableDeferred<Unit>()

    override suspend fun awaitRoom() {
        if (owed.get() < OwedAnswers.MOST) return
        val mine = CompletableDeferred<Unit>()
        waiting = mine
        mine.await()
    }

    override fun noneLeft() {
        owed.set(0)
        waiting.complete(Unit)
    }
}

class OwedAnswersLincheckTest {
    private fun options(): ModelCheckingOptions =
        ModelCheckingOptions()
            .iterations(0)
            .invocationsPerIteration(5000)
            .addCustomScenario {
                parallel {
                    thread { actor(OwedAnswersModel::read) }
                    thread { actor(OwedAnswersModel::send) }
                }
            }

    @Test
    fun aReadThatWaitsForRoomAlwaysGoesOnOnceTheAnswersLeft() {
        options().check(OwedAnswersAsBuiltModel::class.java)
    }

    @Test
    fun lookingForRoomBeforeTheWaitIsKnownLosesTheWakeUp() {
        assertFailsWith<LincheckAssertionError> { options().check(CheckedTooEarlyModel::class.java) }
    }
}
