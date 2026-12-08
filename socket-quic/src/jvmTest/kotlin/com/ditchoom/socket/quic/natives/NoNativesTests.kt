package com.ditchoom.socket.quic.natives

import java.io.File
import java.lang.management.ManagementFactory
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.test.fail

/** With no quiche natives on the classpath, every connect and serve is refused with the artifact that has them. */
class NoNativesTests {
    @Test
    fun everyConnectAndServeIsRefusedWithTheArtifactToAdd() {
        val artifact = "socket-quic-natives-${hostOs()}-${hostArch()}"
        val refusal = "NativesMissing(add com.ditchoom:$artifact to the runtime classpath)"
        assertEquals(List(4) { refusal }, answersWithoutNatives())
    }

    private fun answersWithoutNatives(): List<String> {
        val entries = System.getProperty("java.class.path").split(File.pathSeparator)
        // The staged natives are a directory of their own; a library's natives (netty's) are in its jar.
        val kept = entries.filterNot { File(it, "META-INF/native").isDirectory }
        assertTrue(kept.size < entries.size, "no natives directory to leave out of $entries")
        val options =
            ManagementFactory.getRuntimeMXBean().inputArguments.filter {
                it.startsWith("--enable-native-access") || it.startsWith("--add-opens")
            }
        val java = File(System.getProperty("java.home"), "bin/java").path
        val command = listOf(java) + options + listOf("-cp", kept.joinToString(File.pathSeparator), NoNativesChild::class.java.name)
        val process = ProcessBuilder(command).redirectErrorStream(true).start()
        val output = process.inputStream.bufferedReader().readLines()
        if (!process.waitFor(CHILD_SECONDS, TimeUnit.SECONDS)) {
            process.destroyForcibly()
            fail("the child did not exit within $CHILD_SECONDS s:\n${output.joinToString("\n")}")
        }
        val answers = output.filter { it.startsWith(NoNativesChild.ANSWER) }.map { it.removePrefix(NoNativesChild.ANSWER) }
        if (answers.isEmpty()) fail("the child exited ${process.exitValue()} without an answer:\n${output.joinToString("\n")}")
        return answers
    }

    private fun hostOs(): String {
        val name = System.getProperty("os.name").lowercase()
        return listOf("linux", "mac", "windows").first { it in name }.let { if (it == "mac") "macos" else it }
    }

    private fun hostArch(): String = if (System.getProperty("os.arch") in setOf("aarch64", "arm64")) "arm64" else "x64"

    private companion object {
        const val CHILD_SECONDS = 60L
    }
}
