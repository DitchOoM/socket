@file:OptIn(InternalQnetApi::class)

package com.ditchoom.udp.natives

import java.io.File
import java.io.IOException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertSame

/** What stops a load is a refusal; one that will be the same at every try is kept, one that may pass is not: the next caller loads. */
class QnetCallsOnceTests {
    private var loads = 0

    /** Answers with each of [answers] in turn; a load past the last fails the test. */
    private fun once(vararg answers: () -> String) = QnetCallsOnce { answers[loads++]() }

    @Test
    fun aLoadStoppedByWhatMayPassIsMadeAgainAndItsAnswerIsKept() {
        val calls = "the calls"
        val full = IOException("Too many open files")
        val once = once({ throw full }, { calls })
        assertSame(full, assertFailsWith<QnetLoadRefusal> { once.ready() }.cause)
        assertSame(calls, once.ready())
        assertSame(calls, once.ready())
        assertEquals(2, loads)
    }

    @Test
    fun aRefusalOfTheLibraryIsKept() {
        val refusal = QnetLoadRefusal.AbiMismatch(expected = 2, actual = 1)
        val once = once({ throw refusal })
        repeat(2) { assertSame(refusal, assertFailsWith<QnetLoadRefusal> { once.ready() }) }
        assertEquals(1, loads)
    }

    @Test
    fun aBindingClassThatDoesNotLinkIsKept() {
        val once = once({ throw NoClassDefFoundError("Could not initialize class") })
        repeat(2) { assertIs<NoClassDefFoundError>(assertFailsWith<QnetLoadRefusal.LoadStopped> { once.ready() }.cause) }
        assertEquals(1, loads)
    }

    private fun loadsOf(
        opens: Int,
        load: () -> String,
    ): Int {
        var loads = 0
        val once =
            QnetCallsOnce {
                loads++
                load()
            }
        repeat(opens) { assertFailsWith<QnetLoadRefusal> { once.ready() } }
        return loads
    }

    /** How often a hundred opens load, for each thing that stops one. */
    @Test
    fun whatStopsEveryLoadIsLoadedOnceAndWhatMayPassAFewTimes() {
        val full = IOException("the write failed")
        val writable = File(System.getProperty("java.io.tmpdir"))
        val causes: Map<String, Pair<Int, () -> String>> =
            mapOf(
                "not allowed" to Pair(1) { throw SecurityException("no") },
                "a folder that is not there" to
                    Pair(1) { throw QnetLibrary.unpackingStopped(File(writable, "not-there-${System.nanoTime()}"), 1, full) },
                "a folder it may not write" to Pair(1) { throw QnetLibrary.unpackingStopped(ReadOnlyFolder, 1, full) },
                "a full disk" to Pair(1) { throw QnetLibrary.unpackingStopped(writable, Long.MAX_VALUE, full) },
                "no descriptor left" to
                    Pair(8) { throw QnetLibrary.unpackingStopped(writable, 1, full) },
            )
        for ((cause, expected) in causes) assertEquals(expected.first, loadsOf(opens = 100, expected.second), cause)
    }

    /** There, with room, and not to be written: said by the folder itself, because a test that runs as root may write any. */
    private object ReadOnlyFolder : File(System.getProperty("java.io.tmpdir")) {
        private fun readResolve(): Any = ReadOnlyFolder

        override fun canWrite(): Boolean = false
    }
}
