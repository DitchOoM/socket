@file:OptIn(ExperimentalForeignApi::class, ExperimentalNativeApi::class)

package com.ditchoom.testkit.flight

import com.ditchoom.buffer.bytes
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.convert
import kotlinx.cinterop.pointed
import kotlinx.cinterop.toKString
import kotlinx.cinterop.usePinned
import platform.posix.EEXIST
import platform.posix.O_APPEND
import platform.posix.O_CREAT
import platform.posix.O_WRONLY
import platform.posix.SEEK_END
import platform.posix.SEEK_SET
import platform.posix.close
import platform.posix.closedir
import platform.posix.errno
import platform.posix.fclose
import platform.posix.fopen
import platform.posix.fputs
import platform.posix.fread
import platform.posix.fseek
import platform.posix.ftell
import platform.posix.fwrite
import platform.posix.getcwd
import platform.posix.getenv
import platform.posix.mkdir
import platform.posix.open
import platform.posix.opendir
import platform.posix.readdir
import platform.posix.write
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

internal actual fun writeBytesFile(
    path: String,
    bytes: com.ditchoom.buffer.ReadBuffer,
): Boolean {
    val at = bytes.position()

    // The C file API takes an array: the boundary copy of a file that is written once, on failure.
    @Suppress("NoByteArrayInProd")
    val array = bytes.readByteArray(bytes.remaining())
    bytes.position(at)
    val file = fopen(path, "wb") ?: return false
    val wrote = if (array.isEmpty()) 0uL else array.usePinned { fwrite(it.addressOf(0), 1.convert(), array.size.convert(), file) }
    return fclose(file) == 0 && wrote.toLong() == array.size.toLong()
}

internal actual fun readBytesFile(
    path: String,
    memory: com.ditchoom.buffer.BufferFactory,
): com.ditchoom.buffer.PlatformBuffer {
    val file = fopen(path, "rb") ?: throw RecordingFileUnreadable(filePathOf(path))
    try {
        if (fseek(file, 0, SEEK_END) != 0) throw RecordingFileUnreadable(filePathOf(path))
        val size = ftell(file)
        if (size < 0 || size > Int.MAX_VALUE || fseek(file, 0, SEEK_SET) != 0) throw RecordingFileUnreadable(filePathOf(path))
        // The C file API fills an array: the boundary copy of a file read once.
        @Suppress("NoByteArrayInProd")
        val array = ByteArray(size.toInt())
        val read = if (array.isEmpty()) 0 else array.usePinned { fread(it.addressOf(0), 1.convert(), array.size.convert(), file) }.toInt()
        if (read != array.size) throw RecordingFileUnreadable(filePathOf(path))
        val buffer = memory.allocate(maxOf(1, array.size).bytes)
        buffer.writeBytes(array, 0, array.size)
        buffer.resetForRead()
        return buffer
    } finally {
        fclose(file)
    }
}

internal actual fun appendText(
    path: String,
    text: String,
): Boolean {
    val fd = open(path, O_WRONLY or O_APPEND or O_CREAT, 0b110_100_100)
    if (fd < 0) return false
    val wrote = text.encodeToByteArray().usePinned { write(fd, it.addressOf(0), it.get().size.convert()) }
    return close(fd) == 0 && wrote.toLong() == text.encodeToByteArray().size.toLong()
}

private fun setting(name: String): String = getenv(name)?.toKString().orEmpty()

internal actual fun repoRelative(path: String): String {
    val root = setting("CORE_FLIGHT_ROOT").ifEmpty { getcwd(null, 0u)?.toKString().orEmpty() }
    return path.removePrefix("$root/")
}

internal actual fun flightLane(): String = setting("CORE_FLIGHT_LANE").ifEmpty { setting("GITHUB_JOB") }.ifEmpty { "local" }

internal actual fun platformTraces(): PlatformTraces {
    val paths = ArrayList<String>()
    val qlog = setting("QUIC_QLOG_DIR")
    val dir = if (qlog.isEmpty()) null else opendir(qlog)
    if (dir != null) {
        while (true) {
            val entry = readdir(dir) ?: break
            val name = entry.pointed.d_name.toKString()
            if (!name.startsWith(".")) paths += "$qlog/$name"
        }
        closedir(dir)
    }
    val keyLog = setting("SSLKEYLOGFILE")
    if (keyLog.isNotEmpty()) paths += keyLog
    val stamps = HashMap<String, FileStamp.Present>()
    for (path in paths) {
        val stamp = fileStamp(path)
        if (stamp is FileStamp.Present) stamps[path] = stamp
    }
    return PlatformTraces(stamps)
}

/** How the file at [path] looks now: when it was last written and its size, or [FileStamp.Missing]. */
internal expect fun fileStamp(path: String): FileStamp

/** Kotlin/Native's test runner has no skip exception: a skipped test returns. */
internal actual fun isTestAbort(failure: Throwable): Boolean = false

/** A frame reads `... kfun:com.example.FooTests#method(){}...`. */
private val FRAME = Regex("""kfun:([\w.]+)#([\w$<>-]+)""")

internal actual fun testNameOf(site: Throwable): SiteName =
    outermostTestFrame(
        site.getStackTrace().mapNotNull { line -> FRAME.find(line)?.let { it.groupValues[1] to it.groupValues[2] } },
    )

internal actual fun captureHeavyIds(): String = setting("CORE_CAPTURE_HEAVY")

internal actual fun newFlightSpill(
    test: TestName,
    directory: String,
): com.ditchoom.trace.FlightSpill? = null

internal actual fun flightLimitBytes(): Long = com.ditchoom.trace.FlightEvidence.DEFAULT_LIMIT_BYTES
