package com.ditchoom.quic.quiche.natives

import java.io.File
import java.lang.management.ManagementFactory
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.fail

/**
 * On a JDK before 21 the JNI backend reads a direct buffer's address through `java.nio`, which needs
 * `--add-opens java.base/java.nio=ALL-UNNAMED` on the class path. Without it a connect answers a refusal that names that flag,
 * not an [UnsupportedOperationException] out of `connect`. JDK 21+ binds through FFM and needs no such flag, so it has nothing to refuse.
 */
class NativeAccessTests {
    @Test
    fun aConnectWithoutTheOpensFlagIsRefusedWithTheFlagToAdd() {
        if (Runtime.version().feature() >= 21) return
        val flag = "--add-opens java.base/java.nio=ALL-UNNAMED"
        val refusal = "NativeAccessClosed(add $flag to the JVM arguments)"
        assertEquals(List(2) { refusal }, answersWithoutTheFlag())
    }

    private fun answersWithoutTheFlag(): List<String> {
        val kept =
            ManagementFactory.getRuntimeMXBean().inputArguments.filterNot { it.startsWith("--add-opens") || it.startsWith("java.base/") }
        val java = File(System.getProperty("java.home"), "bin/java").path
        val command = listOf(java) + kept + listOf("-cp", System.getProperty("java.class.path"), NativeAccessChild::class.java.name)
        val process = ProcessBuilder(command).redirectErrorStream(true).start()
        val output = process.inputStream.bufferedReader().readLines()
        if (!process.waitFor(CHILD_SECONDS, TimeUnit.SECONDS)) {
            process.destroyForcibly()
            fail("the child did not exit within $CHILD_SECONDS s:\n${output.joinToString("\n")}")
        }
        val answers = output.filter { it.startsWith(NativeAccessChild.ANSWER) }.map { it.removePrefix(NativeAccessChild.ANSWER) }
        if (answers.isEmpty()) fail("the child exited ${process.exitValue()} without an answer:\n${output.joinToString("\n")}")
        return answers
    }

    private companion object {
        const val CHILD_SECONDS = 60L
    }
}
