package com.ditchoom.network

import java.io.File
import java.lang.management.ManagementFactory
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.fail

/** A program may run where native access is refused outright (JDK 24 and newer): the monitor that listens to the kernel cannot be made there, the one that polls can. */
class MonitorNativeAccessTests {
    @Test
    fun aMonitorWhereNativeAccessIsDeniedPolls() {
        if (Runtime.version().feature() < 24) return
        assertEquals(List(2) { "polls" }, answersOfAChild("--illegal-native-access=deny"))
    }

    private fun answersOfAChild(flag: String): List<String> {
        val kept = ManagementFactory.getRuntimeMXBean().inputArguments.filterNot { it.startsWith("--enable-native-access") }
        val java = File(System.getProperty("java.home"), "bin/java").path
        // The JDK 21 classes ahead of the ones they shadow, as the jar has them.
        val (newer, base) = System.getProperty("java.class.path").split(File.pathSeparator).partition { "java21" in it }
        val classpath = (newer + base).joinToString(File.pathSeparator)
        val process =
            ProcessBuilder(listOf(java) + kept + flag + listOf("-cp", classpath, MonitorNativeAccessChild::class.java.name))
                .redirectErrorStream(true)
                .start()
        val output = process.inputStream.bufferedReader().readLines()
        if (!process.waitFor(CHILD_SECONDS, TimeUnit.SECONDS)) {
            process.destroyForcibly()
            fail("the child did not exit within $CHILD_SECONDS s:\n${output.joinToString("\n")}")
        }
        val answers =
            output.filter { it.startsWith(MonitorNativeAccessChild.ANSWER) }.map { it.removePrefix(MonitorNativeAccessChild.ANSWER) }
        if (answers.isEmpty()) fail("the child exited ${process.exitValue()} without an answer:\n${output.joinToString("\n")}")
        return answers
    }

    private companion object {
        const val CHILD_SECONDS = 60L
    }
}

/** A process with the flag [MonitorNativeAccessTests] starts it with: prints how the monitor of this JVM hears of a change, twice. */
internal object MonitorNativeAccessChild {
    const val ANSWER = "ANSWER "

    @JvmStatic
    fun main(args: Array<String>) {
        repeat(2) {
            val answer =
                runCatching {
                    val monitor = defaultJvmNetworkMonitor()
                    val how = if (monitor.capability.mechanism is MonitorMechanism.Polled) "polls" else "listens"
                    monitor.close()
                    how
                }.fold({ it }, { "threw $it" })
            println(ANSWER + answer)
        }
        Runtime.getRuntime().halt(0)
    }
}
