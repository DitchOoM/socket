package com.ditchoom.network

import com.ditchoom.testshared.ChildJvm
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals

/** A program may run where native access is refused outright (JDK 24 and newer): the monitor that listens to the kernel cannot be made there, the one that polls can. */
class MonitorNativeAccessTests {
    @Test
    fun aMonitorWhereNativeAccessIsDeniedPolls() {
        if (Runtime.version().feature() < 24) return
        assertEquals(List(2) { "polls" }, answersOfAChild("--illegal-native-access=deny"))
    }

    private fun answersOfAChild(flag: String): List<String> {
        // The JDK 21 classes ahead of the ones they shadow, as the jar has them.
        val (newer, base) = System.getProperty("java.class.path").split(File.pathSeparator).partition { "java21" in it }
        val classPath = (newer + base).joinToString(File.pathSeparator)
        return ChildJvm.answers(MonitorNativeAccessChild::class.java, MonitorNativeAccessChild.ANSWER, listOf(flag), classPath)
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
