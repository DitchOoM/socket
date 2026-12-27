package com.ditchoom.file.path

import com.ditchoom.outcome.FailureKind
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

class FilePathTests {
    private fun path(text: String): FilePath = FilePath.of(text).fold({ it }, { error("$it") })

    private fun problem(text: String): PathProblem =
        FilePath.of(text).fold({ error("$text was a path") }, { assertIs<InvalidPath>(it).why })

    // The unpaired surrogates are joined at run time: folded into a constant, Kotlin/JS can write one out as "?".
    @Test
    fun aPathIsRefusedOnlyForWhatNoFileSystemCanHold() {
        assertEquals(PathProblem.Empty, problem(""))
        assertEquals(PathProblem.ContainsNul, problem("a\u0000b"))
        assertEquals(PathProblem.NotUnicode, problem(charArrayOf('a', Char(0xD800), 'b').concatToString()))
        assertEquals(PathProblem.NotUnicode, problem(charArrayOf('a', Char(0xDC00)).concatToString()))
        assertEquals("a/😀", path("a/😀").text, "a surrogate pair is text")
    }

    @Test
    fun aPathKnowsItsNameItsParentAndItsSegments() {
        val p = path("/var/log/app.log")
        assertEquals("app.log", p.name)
        assertEquals(listOf("var", "log", "app.log"), p.segments)
        assertTrue(p.isAbsolute)
        assertEquals("/var/log", p.parent?.text)
        assertEquals("/var", p.parent?.parent?.text)
        assertEquals(FilePath.Root, p.parent?.parent?.parent)
        assertNull(FilePath.Root.parent)
        assertNull(path("single").parent)
        assertEquals("rel", path("rel/leaf").parent?.text)
    }

    @Test
    fun aJoinNeverEscapesItsDirectory() {
        assertEquals("/a/b/c", path("/a").resolve("b/c").fold({ it.text }, { error("$it") }))
        assertEquals("/a/b", path("/a/").resolve("b").fold({ it.text }, { error("$it") }))
        assertEquals(
            PathProblem.EscapesDirectory,
            assertIs<InvalidPath>(path("/a").resolve("../x").fold({ error("$it") }, { it })).why,
        )
        assertEquals(
            PathProblem.EscapesDirectory,
            assertIs<InvalidPath>(path("/a").resolve("/etc").fold({ error("$it") }, { it })).why,
        )
    }

    @Test
    fun aTextThatIsNoPathIsAWrongCall() {
        val failure = InvalidPath(PathProblem.Empty)
        assertEquals(FailureKind.wrongCall, failure.kind)
        assertEquals("Failure/InvalidPath(why=Empty)", failure.toString())
    }
}
