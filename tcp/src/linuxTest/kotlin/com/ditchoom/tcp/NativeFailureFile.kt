@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class, kotlin.experimental.ExperimentalNativeApi::class)

package com.ditchoom.tcp

import com.ditchoom.io.loop.uring.IoUringManager
import kotlinx.cinterop.toKString
import platform.posix.EEXIST
import platform.posix.errno
import platform.posix.fclose
import platform.posix.fopen
import platform.posix.fputs
import platform.posix.getcwd
import platform.posix.getenv
import platform.posix.mkdir

/**
 * A red Linux native test's evidence, written where every CI lane uploads on failure (each module's build/core-flight, the same
 * directory the JVM flight recorder uses): `<TestClass>/<method>.native-snapshot.txt` holding the failure with its stack, every
 * handshake snapshot the test's connects took ([FailureDetail]) and the io_uring loop's counters. Written only on a failure.
 */
internal object NativeFailureFile {
    /** Where the test that made [site] files its evidence, once it failed with [failure]; the path, or why not. */
    fun write(
        site: Throwable,
        failure: Throwable,
    ): String =
        try {
            val (testClass, method) = nameOf(site)
            val root =
                getenv("CORE_FLIGHT_DIR")?.toKString()?.takeIf { it.isNotEmpty() }
                    ?: ((getcwd(null, 0u)?.toKString() ?: ".") + "/build/core-flight")
            val directory = "$root/$testClass"
            var prefix = if (directory.startsWith("/")) "" else "."
            for (part in directory.split('/').filter { it.isNotEmpty() }) {
                prefix = "$prefix/$part"
                if (mkdir(prefix, 0b111_111_101u) != 0 && errno != EEXIST) return "no file: could not create $directory"
            }
            val path = "$directory/$method.native-snapshot.txt"
            val file = fopen(path, "w") ?: return "no file: could not open $path"
            val text =
                buildString {
                    appendLine("failure: $failure")
                    appendLine()
                    appendLine("handshake snapshots (${FailureDetail.recent().size}):")
                    FailureDetail.recent().forEach { appendLine("  $it") }
                    appendLine()
                    appendLine(ErrnosSeen.describe())
                    appendLine(IoUringManager.diagnosticSnapshot())
                    appendLine()
                    appendLine(failure.stackTraceToString())
                }
            fputs(text, file)
            fclose(file)
            path
        } catch (e: Throwable) {
            "no file: $e"
        }

    /** A frame reads `... kfun:com.example.FooTests#method(){}...`. */
    private val FRAME = Regex("""kfun:([\w.]+)#([\w$<>-]+)""")

    private fun nameOf(site: Throwable): Pair<String, String> {
        val frames =
            site.getStackTrace().mapNotNull { line ->
                FRAME.find(line)?.let { found -> found.groupValues[1].substringAfterLast('.') to found.groupValues[2] }
            }
        return frames.lastOrNull { (owner, _) -> owner.endsWith("Tests") || owner.endsWith("Test") } ?: ("unnamed" to "test")
    }
}
