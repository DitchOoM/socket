@file:OptIn(InternalSocketApi::class)

package com.ditchoom.transport

import org.jetbrains.lincheck.LincheckAssertionError
import org.jetbrains.lincheck.datastructures.ModelCheckingOptions
import org.jetbrains.lincheck.datastructures.Operation
import org.jetbrains.lincheck.datastructures.Validate
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertFailsWith

/**
 * [LastSaid] model checked: a speaker says two words while a listener comes. Whoever is first, the listener hears the last word, and no word twice.
 *
 * [LooksThenListens] is the control: it reads the word and then puts the listener there, so a word said between the two is lost. It must fail.
 */
abstract class LastSaidModel {
    private val heard = CopyOnWriteArrayList<Int>()

    @Volatile
    private var said = 0

    @Volatile
    private var listens = false

    protected abstract fun speak(word: Int)

    protected abstract fun listen(by: (Int) -> Unit)

    @Operation(nonParallelGroup = "speaker")
    fun say() {
        val next = said + 1
        speak(next)
        said = next
    }

    @Operation(runOnce = true)
    fun comes() {
        listen { heard += it }
        listens = true
    }

    @Validate
    fun theLastWordIsHeardOnce() {
        check(heard.toSet().size == heard.size) { "heard twice: $heard" }
        if (listens && said > 0) check(said in heard) { "the last word, $said, was not heard: $heard" }
    }
}

class LastSaidStoreModel : LastSaidModel() {
    private val word = LastSaid<Int>()

    override fun speak(word: Int) = this.word.say(word)

    override fun listen(by: (Int) -> Unit) = word.whenSaid(by)
}

class LooksThenListens : LastSaidModel() {
    @Volatile
    private var unheard = 0

    @Volatile
    private var listener: (Int) -> Unit = { unheard = it }

    override fun speak(word: Int) = listener(word)

    override fun listen(by: (Int) -> Unit) {
        val was = unheard
        listener = by
        if (was > 0) by(was)
    }
}

private fun options() =
    ModelCheckingOptions()
        .iterations(0)
        .invocationsPerIteration(3_000)
        .addCustomScenario {
            parallel {
                thread {
                    actor(LastSaidModel::say)
                    actor(LastSaidModel::say)
                }
                thread { actor(LastSaidModel::comes) }
            }
        }

class LastSaidLincheckTest {
    @Test
    fun aListenerThatComesWhileAWordIsSaidHearsIt() = options().check(LastSaidStoreModel::class.java)
}

class LooksThenListensLincheckTest {
    @Test
    fun aWordSaidBetweenTheLookAndTheListenerIsCaught() {
        val found = assertFailsWith<LincheckAssertionError> { options().check(LooksThenListens::class.java) }
        assertContains(found.stackTraceToString(), "the last word")
    }
}
