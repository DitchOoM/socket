package com.ditchoom.udp

import java.io.File
import java.lang.management.ManagementFactory
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.fail

/**
 * On a JDK before 21 the JNI backend reads a direct buffer's address through `java.nio`, which needs
 * `--add-opens java.base/java.nio=ALL-UNNAMED` on the class path. Without it opening a link answers a refusal that names that flag,
 * not an [UnsupportedOperationException] out of the open. JDK 21+ binds through FFM and needs no such flag, so it has nothing to refuse.
 * A host where the library cannot be loaded at all is served by the JDK's engine.
 */
class NativeAccessTests {
    @Test
    fun anOpenWithoutTheOpensFlagIsRefusedWithTheFlagToAdd() {
        if (Runtime.version().feature() >= 21) return
        val refusal = "NativeAccessClosed --add-opens java.base/java.nio=ALL-UNNAMED"
        assertEquals(List(2) { refusal }, answersOfAChild())
    }

    /** A read-only root and no writable temporary directory: the library cannot be extracted, and the JDK's own engine needs none. */
    @Test
    fun anOpenWhereTheLibraryCannotBeWrittenAnywhereIsTheJdkEngines() {
        assertEquals(List(2) { "opened" }, answersOfAChild(OPENS, "-Djava.io.tmpdir=/nonexistent-directory-of-a-test"))
    }

    /** JDK 24 and newer can refuse native access outright; the JDK's own engine asks for none. */
    @Test
    fun anOpenWhereNativeAccessIsDeniedIsTheJdkEngines() {
        if (Runtime.version().feature() < 24) return
        assertEquals(List(2) { "opened" }, answersOfAChild(OPENS, "--illegal-native-access=deny"))
    }

    /** The JDK's refusals of a family it was told not to have are no IOExceptions. */
    @Test
    fun onAJvmWithoutIpv6EveryRefusalOfItIsTyped() {
        assertEquals(
            listOf("UdpBindException", "UdpConnectException", "Dropped(reason=PathGone)"),
            answersOfAChild(OPENS, "-Djava.net.preferIPv4Stack=true", child = Ipv4OnlyChild::class.java),
        )
    }

    private fun answersOfAChild(
        vararg flags: String,
        child: Class<*> = NativeAccessChild::class.java,
    ): List<String> {
        val kept =
            ManagementFactory.getRuntimeMXBean().inputArguments.filterNot {
                it.startsWith("--add-opens") || it.startsWith("java.base/") || it.startsWith("--enable-native-access")
            }
        val java = File(System.getProperty("java.home"), "bin/java").path
        val command = listOf(java) + kept + flags + listOf("-cp", System.getProperty("java.class.path"), child.name)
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
        const val OPENS = "--add-opens=java.base/java.nio=ALL-UNNAMED"
        const val CHILD_SECONDS = 60L
    }
}
