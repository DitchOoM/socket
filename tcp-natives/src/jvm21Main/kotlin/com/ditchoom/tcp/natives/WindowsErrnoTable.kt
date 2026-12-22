@file:Suppress("unused") // Loaded at runtime via multi-release JAR, shadows the jvmMain version
@file:OptIn(InternalIoApi::class)

package com.ditchoom.tcp.natives

import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.JdkErrnoTable
import java.lang.foreign.Arena
import java.lang.foreign.FunctionDescriptor
import java.lang.foreign.Linker
import java.lang.foreign.SymbolLookup
import java.lang.foreign.ValueLayout

/**
 * JDK 21+: Windows' own words for the Winsock errors, from `FormatMessageW(FORMAT_MESSAGE_FROM_SYSTEM | FORMAT_MESSAGE_IGNORE_INSERTS,
 * ..., language 0)`: the call the JDK makes for the message of a socket exception (OpenJDK `jni_util_md.c getLastErrorString`, which also
 * drops the final CR, LF and '.'), in the same process, so the same language. `kernel32` is in the process already: no library of ours.
 * Each text is filed under the Linux errno [JdkErrnoTable.LINUX_ERRNOS] numbers its error means, the numbering every [JdkErrnoTable.Built]
 * uses.
 */
@InternalTcpNatApi
object WindowsErrnoTable {
    fun build(): JdkErrnoTable =
        try {
            val linker = Linker.nativeLinker()
            val symbol =
                SymbolLookup
                    .libraryLookup("kernel32", Arena.global())
                    .find("FormatMessageW")
                    .orElse(null) ?: return JdkErrnoTable.Unavailable("kernel32 does not export FormatMessageW")
            val call =
                linker.downcallHandle(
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
            val texts = ArrayList<String>(WINSOCK.size)
            val errnos = ArrayList<Int>(WINSOCK.size)
            Arena.ofConfined().use { arena ->
                val buffer = arena.allocate(TEXT_CHARS * 2L)
                for ((winsock, errno) in WINSOCK) {
                    val written =
                        call.invokeExact(
                            FROM_SYSTEM or IGNORE_INSERTS,
                            java.lang.foreign.MemorySegment.NULL,
                            winsock,
                            0,
                            buffer,
                            TEXT_CHARS,
                            java.lang.foreign.MemorySegment.NULL,
                        ) as Int
                    if (written <= 0) return JdkErrnoTable.Unavailable("FormatMessageW($winsock) wrote no text")
                    var end = written
                    if (end > MIN_TRIMMED) {
                        if (buffer.getAtIndex(ValueLayout.JAVA_CHAR, end - 1L) == '\n') end--
                        if (buffer.getAtIndex(ValueLayout.JAVA_CHAR, end - 1L) == '\r') end--
                        if (buffer.getAtIndex(ValueLayout.JAVA_CHAR, end - 1L) == '.') end--
                    }
                    val text = CharArray(end) { buffer.getAtIndex(ValueLayout.JAVA_CHAR, it.toLong()) }
                    texts.add(String(text))
                    errnos.add(errno)
                }
            }
            JdkErrnoTable.Built(texts.toTypedArray(), errnos.toIntArray())
        } catch (refused: LinkageError) {
            JdkErrnoTable.Unavailable("kernel32 FormatMessageW did not link: ${refused.message}")
        } catch (refused: IllegalArgumentException) {
            JdkErrnoTable.Unavailable("kernel32 could not be looked up: ${refused.message}")
        }

    private const val FROM_SYSTEM = 0x00001000
    private const val IGNORE_INSERTS = 0x00000200
    private const val TEXT_CHARS = 512
    private const val MIN_TRIMMED = 3

    /** The Winsock error (`WSAE*`) and the Linux errno of [JdkErrnoTable] it means. EPERM, EPIPE and ENFILE have no Winsock error. */
    private val WINSOCK: List<Pair<Int, Int>> =
        listOf(
            10013 to JdkErrnoTable.EACCES, // WSAEACCES
            10022 to JdkErrnoTable.EINVAL, // WSAEINVAL
            10024 to JdkErrnoTable.EMFILE, // WSAEMFILE
            10048 to JdkErrnoTable.EADDRINUSE, // WSAEADDRINUSE
            10049 to JdkErrnoTable.EADDRNOTAVAIL, // WSAEADDRNOTAVAIL
            10050 to JdkErrnoTable.ENETDOWN, // WSAENETDOWN
            10051 to JdkErrnoTable.ENETUNREACH, // WSAENETUNREACH
            10053 to JdkErrnoTable.ECONNABORTED, // WSAECONNABORTED
            10054 to JdkErrnoTable.ECONNRESET, // WSAECONNRESET
            10057 to JdkErrnoTable.ENOTCONN, // WSAENOTCONN
            10060 to JdkErrnoTable.ETIMEDOUT, // WSAETIMEDOUT
            10061 to JdkErrnoTable.ECONNREFUSED, // WSAECONNREFUSED
            10064 to JdkErrnoTable.EHOSTDOWN, // WSAEHOSTDOWN
            10065 to JdkErrnoTable.EHOSTUNREACH, // WSAEHOSTUNREACH
        )
}
