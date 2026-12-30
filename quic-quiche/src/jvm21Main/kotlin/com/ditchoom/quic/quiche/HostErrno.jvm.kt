@file:Suppress("unused") // Loaded at runtime via multi-release JAR, shadows the jvmMain version
@file:OptIn(InternalIoApi::class)

package com.ditchoom.quic.quiche

import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.JdkErrnoTable
import com.ditchoom.io.PreparedErrnoTable
import com.ditchoom.io.WindowsErrnoTable
import java.lang.foreign.Arena
import java.lang.foreign.FunctionDescriptor
import java.lang.foreign.Linker
import java.lang.foreign.MemorySegment
import java.lang.foreign.SymbolLookup
import java.lang.foreign.ValueLayout
import java.nio.charset.Charset

/**
 * This process's [JdkErrnoTable]. Finding libc's symbol loads a library of the JDK's, which a process with no descriptor left cannot
 * do, so the table is built by [prepareHostErrnoTable] before a socket is opened and only read where a failure is mapped.
 */
private val hostTable = PreparedErrnoTable(build = ::buildHostErrnoTable)

/**
 * JDK 21+ shadow of the base `hostErrnoTable`: on Linux, libc's own `strerror_r` for each errno of [JdkErrnoTable.LINUX_ERRNOS],
 * called through `java.lang.foreign` (libc is in the process already: no library of ours), decoded the way the JDK decodes the
 * same call (`sun.jnu.encoding`, `JNU_NewStringPlatform`). On Windows, kernel32 `FormatMessageW` for the Winsock errors of
 * [WindowsErrnoTable] (the call `:tcp-natives` makes too; tried on an English Windows only). Darwin's libc is not localized, so it is
 * [JdkErrnoTable.NotLocalized].
 */
internal fun hostErrnoTable(): JdkErrnoTable = hostTable.current

internal fun prepareHostErrnoTable(on: com.ditchoom.io.OffCaller): Boolean {
    hostTable.prepare(on)
    return hostTable.kept
}

private fun buildHostErrnoTable(): JdkErrnoTable {
    // First of all of java.lang.foreign: see com.ditchoom.io.ForeignMemory.
    MemorySegment.NULL.address().let { }
    val os = System.getProperty("os.name").orEmpty()
    if (os.startsWith("Windows")) return buildWindowsTable()
    if (os != "Linux") return JdkErrnoTable.NotLocalized
    return try {
        val linker = Linker.nativeLinker()
        val libc = linker.defaultLookup()
        // glibc's plain `strerror_r` is the GNU variant (returns char *); its `__xpg_strerror_r` and musl's `strerror_r` are the
        // POSIX one (returns int, fills the buffer), the one shape both can be called as.
        val symbol =
            libc.find("__xpg_strerror_r").or { libc.find("strerror_r") }.orElse(null)
                ?: return JdkErrnoTable.Unavailable("libc exports neither __xpg_strerror_r nor strerror_r")
        val call =
            linker.downcallHandle(
                symbol,
                FunctionDescriptor.of(ValueLayout.JAVA_INT, ValueLayout.JAVA_INT, ValueLayout.ADDRESS, ValueLayout.JAVA_LONG),
            )
        val charset = System.getProperty("sun.jnu.encoding")?.let { Charset.forName(it) } ?: Charset.defaultCharset()
        val errnos = JdkErrnoTable.LINUX_ERRNOS
        val texts = Array(errnos.size) { "" }
        Arena.ofConfined().use { arena ->
            val buffer = arena.allocate(TEXT_BYTES.toLong())
            for (i in errnos.indices) {
                buffer.set(ValueLayout.JAVA_BYTE, 0L, 0)
                val status = call.invokeExact(errnos[i], buffer, TEXT_BYTES.toLong()) as Int
                if (status != 0) return JdkErrnoTable.Unavailable("strerror_r(${errnos[i]}) answered $status")
                val length = lengthOfText(buffer)
                if (length <= 0) return JdkErrnoTable.Unavailable("strerror_r(${errnos[i]}) wrote no text")
                texts[i] = charset.decode(buffer.asSlice(0L, length.toLong()).asByteBuffer()).toString()
            }
        }
        JdkErrnoTable.Built(texts, errnos)
    } catch (refused: LinkageError) {
        JdkErrnoTable.Unavailable("libc strerror_r did not link: ${refused.message}")
    } catch (refused: IllegalArgumentException) {
        JdkErrnoTable.Unavailable("sun.jnu.encoding is not a charset: ${refused.message}")
    }
}

private fun lengthOfText(buffer: MemorySegment): Int {
    var length = 0
    while (length < TEXT_BYTES && buffer.get(ValueLayout.JAVA_BYTE, length.toLong()).toInt() != 0) length++
    return length
}

private const val TEXT_BYTES = 512

private fun buildWindowsTable(): JdkErrnoTable =
    try {
        val symbol =
            SymbolLookup
                .libraryLookup("kernel32", Arena.global())
                .find("FormatMessageW")
                .orElse(null) ?: return JdkErrnoTable.Unavailable("kernel32 does not export FormatMessageW")
        val call =
            Linker.nativeLinker().downcallHandle(
                symbol,
                FunctionDescriptor.of(
                    ValueLayout.JAVA_INT,
                    ValueLayout.JAVA_INT,
                    ValueLayout.ADDRESS,
                    ValueLayout.JAVA_INT,
                    ValueLayout.JAVA_INT,
                    ValueLayout.ADDRESS,
                    ValueLayout.JAVA_INT,
                    ValueLayout.ADDRESS,
                ),
            )
        Arena.ofConfined().use { arena ->
            val buffer = arena.allocate(WINDOWS_TEXT_CHARS * 2L)
            WindowsErrnoTable.build { winsock ->
                // FORMAT_MESSAGE_FROM_SYSTEM | FORMAT_MESSAGE_IGNORE_INSERTS, language 0: the JDK's own call for a socket error.
                val written =
                    call.invokeExact(
                        0x00001000 or 0x00000200,
                        MemorySegment.NULL,
                        winsock,
                        0,
                        buffer,
                        WINDOWS_TEXT_CHARS,
                        MemorySegment.NULL,
                    ) as Int
                if (written <= 0) null else String(CharArray(written) { buffer.getAtIndex(ValueLayout.JAVA_CHAR, it.toLong()) })
            }
        }
    } catch (refused: LinkageError) {
        JdkErrnoTable.Unavailable("kernel32 FormatMessageW did not link: ${refused.message}")
    } catch (refused: IllegalArgumentException) {
        JdkErrnoTable.Unavailable("kernel32 could not be looked up: ${refused.message}")
    }

private const val WINDOWS_TEXT_CHARS = 512
