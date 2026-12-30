@file:Suppress("unused") // Loaded at runtime via multi-release JAR, shadows the jvmMain version
@file:OptIn(InternalIoApi::class)

package com.ditchoom.tcp.natives

import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.JdkErrnoTable
import com.ditchoom.io.WindowsErrnoTable
import java.lang.foreign.Arena
import java.lang.foreign.FunctionDescriptor
import java.lang.foreign.Linker
import java.lang.foreign.MemorySegment
import java.lang.foreign.SymbolLookup
import java.lang.foreign.ValueLayout

/**
 * JDK 21+: kernel32 `FormatMessageW(FROM_SYSTEM | IGNORE_INSERTS, language 0)` through `java.lang.foreign`, the call the JDK makes for the
 * message of a socket exception, in the same process, so the same language. The errors and the trimming are [WindowsErrnoTable]'s.
 * `:quic-quiche` has the same call in its own FFM tier (the two tiers cannot share a module without a third multi-release jar).
 * Tried on an English Windows only.
 */
@InternalTcpNatApi
object WindowsFormatMessage {
    init {
        // First of all of java.lang.foreign: see com.ditchoom.io.ForeignMemory.
        MemorySegment.NULL.address().let { }
    }

    fun table(): JdkErrnoTable =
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
                val buffer = arena.allocate(TEXT_CHARS * 2L)
                WindowsErrnoTable.build { winsock ->
                    val written =
                        call.invokeExact(
                            FROM_SYSTEM or IGNORE_INSERTS,
                            MemorySegment.NULL,
                            winsock,
                            0,
                            buffer,
                            TEXT_CHARS,
                            MemorySegment.NULL,
                        ) as Int
                    if (written <= 0) null else String(CharArray(written) { buffer.getAtIndex(ValueLayout.JAVA_CHAR, it.toLong()) })
                }
            }
        } catch (refused: LinkageError) {
            JdkErrnoTable.Unavailable("kernel32 FormatMessageW did not link: ${refused.message}")
        } catch (refused: IllegalArgumentException) {
            JdkErrnoTable.Unavailable("kernel32 could not be looked up: ${refused.message}")
        } catch (denied: IllegalCallerException) {
            JdkErrnoTable.Unavailable("kernel32 may not be called: ${denied.message}")
        }

    private const val FROM_SYSTEM = 0x00001000
    private const val IGNORE_INSERTS = 0x00000200
    private const val TEXT_CHARS = 512
}
