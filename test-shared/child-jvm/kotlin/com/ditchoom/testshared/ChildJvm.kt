package com.ditchoom.testshared

import java.io.File
import java.lang.management.ManagementFactory
import java.util.concurrent.TimeUnit
import kotlin.test.fail

/**
 * A JVM of this JVM's JDK and class path that a test starts for what only a process can have: a flag, a missing folder. It gets the options
 * the test names and this JVM's system properties, and nothing else this JVM was started with: a recording or an agent of the test worker
 * is not the child's, and can keep it from starting.
 */
object ChildJvm {
    private const val SECONDS = 60L

    /** The variables a JVM takes options from. */
    private val optionVariables = listOf("JAVA_TOOL_OPTIONS", "JDK_JAVA_OPTIONS", "_JAVA_OPTIONS")

    /** What this JVM was opened with for native code: the options of a child that uses it, which has no memory with an address on Java 17 without them. */
    fun nativeAccess(): List<String> =
        ManagementFactory.getRuntimeMXBean().inputArguments.filter {
            it.startsWith("--enable-native-access") || it.startsWith("--add-opens")
        }

    /** What a child is started with besides the options its test names: the system properties among [inputs], a JVM's own arguments. */
    fun inherited(inputs: List<String>): List<String> = inputs.filter { it.startsWith("-D") }

    /** [main] with [options], not started; its errors go to its output. */
    fun of(
        main: Class<*>,
        options: List<String>,
        classPath: String = System.getProperty("java.class.path"),
    ): ProcessBuilder {
        val java = File(System.getProperty("java.home"), "bin/java").path
        val inherited = inherited(ManagementFactory.getRuntimeMXBean().inputArguments)
        val builder = ProcessBuilder(listOf(java) + inherited + options + listOf("-cp", classPath, main.name)).redirectErrorStream(true)
        optionVariables.forEach { builder.environment().remove(it) }
        return builder
    }

    /** What [main] printed after [mark], a line each, once it ended by itself; a child that says nothing fails the test with its output. */
    fun answers(
        main: Class<*>,
        mark: String,
        options: List<String>,
        classPath: String = System.getProperty("java.class.path"),
    ): List<String> {
        val process = of(main, options, classPath).start()
        val output = process.inputStream.bufferedReader().readLines()
        if (!process.waitFor(SECONDS, TimeUnit.SECONDS)) {
            process.destroyForcibly()
            fail("the child did not exit within $SECONDS s:\n${output.joinToString("\n")}")
        }
        val answers = output.filter { it.startsWith(mark) }.map { it.removePrefix(mark) }
        if (answers.isEmpty()) fail("the child exited ${process.exitValue()} without an answer:\n${output.joinToString("\n")}")
        return answers
    }
}
