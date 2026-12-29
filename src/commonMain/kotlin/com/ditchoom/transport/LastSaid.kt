@file:OptIn(ExperimentalAtomicApi::class)

package com.ditchoom.transport

import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi

/**
 * What one speaker says and one listener hears, whichever comes first: a listener that comes late hears the last word, and each new one. Any
 * thread; a word said as the listener comes may be heard before the last one.
 */
@InternalSocketApi
class LastSaid<T : Any> {
    private sealed interface Word<out T> {
        data object Unsaid : Word<Nothing>

        /** Said while nobody listened. */
        class Said<T>(
            val what: T,
        ) : Word<T>

        class Heard<T>(
            val by: (T) -> Unit,
        ) : Word<T>
    }

    private val word = AtomicReference<Word<T>>(Word.Unsaid)

    /** Says [what]. One speaker. */
    fun say(what: T) {
        while (true) {
            val was = word.load()
            if (was is Word.Heard) return was.by(what)
            if (word.compareAndSet(was, Word.Said(what))) return
        }
    }

    /** [by] hears the last word said, now, and each one after it. One listener. */
    fun whenSaid(by: (T) -> Unit) {
        val was = word.exchange(Word.Heard(by))
        if (was is Word.Said) by(was.what)
    }
}
