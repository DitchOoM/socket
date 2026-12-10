package com.ditchoom.api.proto

import com.tschuchort.compiletesting.JvmCompilationResult
import com.tschuchort.compiletesting.KotlinCompilation
import com.tschuchort.compiletesting.SourceFile
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.test.fail

/**
 * One test per file under `src/test/resources/must-not-compile`: each of those sources is a whole file in package
 * `case` whose one `// BREAK` line is the only thing wrong with it. Compiling the file with that line replaced by
 * its `// FIX:` line has to succeed — so what a case shows is the mistake it names, not some other mistake — and
 * compiling it as it stands has to fail with every error on that line.
 */
class MustNotCompileTest {
    @Test
    fun realtimeOverHttp1() = assertBrokenOnlyAtItsBreakLine("realtimeOverHttp1")

    @Test
    fun alertsOverSse() = assertBrokenOnlyAtItsBreakLine("alertsOverSse")

    @Test
    fun newsOverMqtt() = assertBrokenOnlyAtItsBreakLine("newsOverMqtt")

    @Test
    fun latestWinsOnMixedChannel() = assertBrokenOnlyAtItsBreakLine("latestWinsOnMixedChannel")

    @Test
    fun sendInsideRead() = assertBrokenOnlyAtItsBreakLine("sendInsideRead")

    @Test
    fun sendOnReceiveOnly() = assertBrokenOnlyAtItsBreakLine("sendOnReceiveOnly")

    @Test
    fun nonExhaustiveAnswer() = assertBrokenOnlyAtItsBreakLine("nonExhaustiveAnswer")

    @Test
    fun serverOverHttp1() = assertBrokenOnlyAtItsBreakLine("serverOverHttp1")

    /** Every case file the directory holds, so a case that is missing is a case that is never checked. */
    @Test
    fun everyCaseFileIsWellFormed() {
        val names = caseNames()
        assertTrue(names.size >= 8, "expected at least 8 cases under ${caseDirectory().path}, found $names")
        for (name in names) readCase(name)
    }

    private fun assertBrokenOnlyAtItsBreakLine(name: String) {
        val case = readCase(name)
        val fixed = compile(name, case.fixed)
        assertEquals(
            KotlinCompilation.ExitCode.OK,
            fixed.exitCode,
            "$name: the FIX line does not compile, so the case is broken for another reason:\n${fixed.messages}",
        )
        val broken = compile(name, case.text)
        assertEquals(
            KotlinCompilation.ExitCode.COMPILATION_ERROR,
            broken.exitCode,
            "$name: the BREAK line compiles:\n${broken.messages}",
        )
        val reported = errorLines(broken.messages)
        assertTrue(reported.isNotEmpty(), "$name: no error names a line in:\n${broken.messages}")
        val elsewhere = reported.filterNot { it == case.breakLine }
        assertTrue(
            elsewhere.isEmpty(),
            "$name: errors on line(s) $elsewhere, not on the BREAK line ${case.breakLine}:\n${broken.messages}",
        )
    }

    private class Case(
        val text: String,
        val breakLine: Int,
        val fixed: String,
    )

    private fun readCase(name: String): Case {
        val lines = caseFile(name).readLines()
        val breaks = lines.withIndex().filter { it.value.trimEnd().endsWith(BREAK_MARK) }.map { it.index }
        assertEquals(1, breaks.size, "$name: expected exactly one line ending in \"$BREAK_MARK\"")
        val fixes = lines.withIndex().filter { it.value.trimStart().startsWith(FIX_MARK) }.map { it.index }
        assertEquals(1, fixes.size, "$name: expected exactly one line holding \"$FIX_MARK\"")
        val at = breaks.single()
        val fix = lines[fixes.single()]
        val fixedLines = lines.toMutableList()
        fixedLines[at] = fix.substring(fix.indexOf(FIX_MARK) + FIX_MARK.length)
        return Case(lines.joinToString("\n") + "\n", at + 1, fixedLines.joinToString("\n") + "\n")
    }

    private fun compile(
        name: String,
        text: String,
    ): JvmCompilationResult {
        val compilation =
            KotlinCompilation().apply {
                sources = listOf(SourceFile.kotlin("$name.kt", text))
                inheritClassPath = true
                jvmTarget = "17"
            }
        return compilation.compile()
    }

    /**
     * The line of every error the compiler reports, from lines it marks `e:`: a compiler that reports one anywhere
     * else fails the case.
     */
    private fun errorLines(messages: String): List<Int> =
        ERROR_AT
            .findAll(messages)
            .map { it.groupValues[1].toInt() }
            .toList()

    private fun caseDirectory(): File {
        val relative = "src/test/resources/must-not-compile"
        val found =
            generateSequence(File(".").absoluteFile) { it.parentFile }
                .map { File(it, relative) }
                .firstOrNull { it.isDirectory }
        return found ?: fail("no $relative directory under ${File(".").absolutePath}")
    }

    private fun caseNames(): List<String> =
        caseDirectory()
            .walkTopDown()
            .filter { it.isFile && it.extension == "kt" }
            .map { it.nameWithoutExtension }
            .sorted()
            .toList()

    private fun caseFile(name: String): File {
        val file = File(caseDirectory(), "$name.kt")
        return if (file.isFile) file else fail("no case file ${file.path}")
    }

    private companion object {
        const val BREAK_MARK = "// BREAK"
        const val FIX_MARK = "// FIX: "

        /** An `e:` line of `e: file:///…/x.kt:12:34 <what is wrong>`: the line is what a case has to point at. */
        val ERROR_AT =
            Regex(
                """^e: .*\.kt:(\d+):""",
                RegexOption.MULTILINE,
            )
    }
}
