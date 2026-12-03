@file:OptIn(ExperimentalAtomicApi::class)

package com.ditchoom.socket.testkit.flight

import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi

/** A report a test body asks for when it fails or stalls: [read] runs then, on the objects it names, as they are. */
class StateNote internal constructor(
    val name: String,
    internal val read: () -> String,
)

/**
 * The running test's state notes. A recorded body [add]s them; when it fails or stalls each is read into
 * `<method>.state.txt` beside its flight recordings, and they are dropped when the outermost body ends. Nothing is read
 * while the test passes.
 */
object StateNotes {
    private val notes = AtomicReference<List<StateNote>>(emptyList())

    /** Reads [read] into the evidence, under [name], if the running test fails or stalls. */
    fun add(
        name: String,
        read: () -> String,
    ) {
        val note = StateNote(name, read)
        while (true) {
            val now = notes.load()
            if (notes.compareAndSet(now, now + note)) return
        }
    }

    internal fun clear() = notes.store(emptyList())

    /** Every note read now, each under its name; a note whose read throws reports what it threw. Empty when none was added. */
    internal fun readAll(): String {
        val text = StringBuilder()
        for (note in notes.load()) {
            val read =
                try {
                    note.read()
                } catch (thrown: Throwable) {
                    "its read threw: ${thrown.stackTraceToString()}"
                }
            text
                .append("== ")
                .append(note.name)
                .append(" ==\n")
                .append(read)
                .append("\n\n")
        }
        return text.toString()
    }
}

/** The longest line a failure's text keeps: a whole-array assertion message is megabytes on one line. */
private const val LINE_KEPT = 4_096

/** [text] with every line past [LINE_KEPT] characters cut there, saying how much was cut. */
internal fun linesCut(text: String): String =
    text.lineSequence().joinToString("\n") { line ->
        if (line.length <= LINE_KEPT) line else line.take(LINE_KEPT) + " … (${line.length - LINE_KEPT} more characters cut)"
    }
