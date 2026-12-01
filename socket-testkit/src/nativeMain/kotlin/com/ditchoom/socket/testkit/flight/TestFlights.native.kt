@file:OptIn(ExperimentalForeignApi::class, ExperimentalNativeApi::class)

package com.ditchoom.socket.testkit.flight

import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.toKString
import platform.posix.EEXIST
import platform.posix.errno
import platform.posix.fclose
import platform.posix.fopen
import platform.posix.fputs
import platform.posix.getcwd
import platform.posix.getenv
import platform.posix.mkdir
import kotlin.experimental.ExperimentalNativeApi

/** `CORE_FLIGHT_DIR`, else `build/core-flight` under the working directory. */
internal actual fun flightDirectory(): String =
    getenv("CORE_FLIGHT_DIR")?.toKString()?.takeIf { it.isNotEmpty() }
        ?: ((getcwd(null, 0u)?.toKString() ?: ".") + "/build/core-flight")

internal actual fun makeDirectories(path: String): Boolean {
    var prefix = if (path.startsWith("/")) "" else "."
    for (part in path.split('/').filter { it.isNotEmpty() }) {
        prefix = "$prefix/$part"
        if (mkdir(prefix, 0b111_111_101u) != 0 && errno != EEXIST) return false
    }
    return true
}

internal actual fun writeTextFile(
    path: String,
    text: String,
): Boolean {
    val file = fopen(path, "w") ?: return false
    val ok = fputs(text, file) >= 0
    return fclose(file) == 0 && ok
}

/** Kotlin/Native's test runner has no skip exception: a skipped test returns. */
internal actual fun isTestAbort(failure: Throwable): Boolean = false

/** A frame reads `... kfun:com.example.FooTests#method(){}...`. */
private val FRAME = Regex("""kfun:([\w.]+)#([\w$<>-]+)""")

internal actual fun testNameOf(site: Throwable): SiteName =
    outermostTestFrame(
        site.getStackTrace().mapNotNull { line -> FRAME.find(line)?.let { it.groupValues[1] to it.groupValues[2] } },
    )
