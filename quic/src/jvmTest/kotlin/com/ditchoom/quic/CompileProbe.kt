package com.ditchoom.quic

import org.jetbrains.kotlin.cli.common.ExitCode
import org.jetbrains.kotlin.cli.jvm.K2JVMCompiler
import java.io.ByteArrayOutputStream
import java.io.PrintStream
import java.nio.file.Files

/**
 * Compiles a Kotlin snippet against this test's own classpath, to prove a line does NOT compile: a shape that is a type
 * (no 0-RTT call on a plain connection) cannot be proved by a normal test, so this runs the compiler. [Result.Compiled] means the
 * snippet was accepted. The same probe as `io`'s, run against `quic`, which opts in to nothing of its own: a snippet is an application.
 */
object CompileProbe {
    sealed interface Result {
        object Compiled : Result

        class Refused(
            val messages: String,
        ) : Result
    }

    fun compile(source: String): Result {
        val dir = Files.createTempDirectory("compile-probe")
        try {
            val file = dir.resolve("Probe.kt")
            Files.writeString(file, source)
            val out = ByteArrayOutputStream()
            val code =
                K2JVMCompiler().exec(
                    PrintStream(out),
                    "-no-stdlib",
                    "-no-reflect",
                    "-nowarn",
                    "-jvm-target",
                    "17",
                    "-opt-in=com.ditchoom.io.ExperimentalIoApi",
                    "-cp",
                    System.getProperty("java.class.path"),
                    "-d",
                    dir.resolve("out").toString(),
                    file.toString(),
                )
            return if (code == ExitCode.OK) Result.Compiled else Result.Refused(out.toString())
        } finally {
            dir.toFile().deleteRecursively()
        }
    }
}
