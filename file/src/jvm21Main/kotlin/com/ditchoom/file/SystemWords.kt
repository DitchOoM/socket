package com.ditchoom.file

import java.lang.foreign.Arena
import java.lang.foreign.FunctionDescriptor
import java.lang.foreign.Linker
import java.lang.foreign.MemorySegment
import java.lang.foreign.SymbolLookup
import java.lang.foreign.ValueLayout.ADDRESS
import java.lang.foreign.ValueLayout.JAVA_BYTE
import java.lang.foreign.ValueLayout.JAVA_CHAR
import java.lang.foreign.ValueLayout.JAVA_INT
import java.lang.invoke.MethodHandle
import java.nio.charset.Charset

/** The words of this process's own C library or Windows, the calls the JDK makes for the reason of a file exception, so they are the same words. */
internal object SystemWords {
    init {
        // First of all of java.lang.foreign: see com.ditchoom.io.ForeignMemory.
        MemorySegment.NULL.address().let { }
    }

    /** The text of the error [code], or an empty one. */
    fun of(code: Int): String =
        try {
            if (System.getProperty("os.name").orEmpty().startsWith("Windows")) windows(code) else unix(code)
        } catch (_: Throwable) {
            // No such function, or a program that forbids foreign calls (`--illegal-native-access=deny`).
            ""
        }

    private fun unix(code: Int): String {
        val text = (Unix.strerror.invokeExact(code) as MemorySegment).reinterpret(LONGEST)
        var length = 0L
        while (text.get(JAVA_BYTE, length) != 0.toByte()) length++
        return Unix.charset.decode(text.asSlice(0, length).asByteBuffer()).toString()
    }

    /** `FormatMessageW(FROM_SYSTEM | IGNORE_INSERTS)` in the user's language, without the line end and the full stop, which the JDK takes off. */
    private fun windows(code: Int): String =
        Arena.ofConfined().use { arena ->
            val room = arena.allocate(LONGEST * 2)
            val none = MemorySegment.NULL
            val length = Windows.formatMessage.invokeExact(0x1200, none, code, 0, room, LONGEST.toInt(), none) as Int
            buildString { for (i in 0 until length) append(room.getAtIndex(JAVA_CHAR, i.toLong())) }.trimEnd('\r', '\n', '.')
        }

    /** The C library's `strerror`, linked once. */
    private object Unix {
        @JvmField
        val strerror: MethodHandle =
            Linker.nativeLinker().let { linker ->
                linker.downcallHandle(linker.defaultLookup().find("strerror").orElseThrow(), FunctionDescriptor.of(ADDRESS, JAVA_INT))
            }

        @JvmField
        val charset: Charset = Charset.forName(System.getProperty("sun.jnu.encoding", "UTF-8"))

        init {
            Arena.ofConfined().use { it.allocate(1L).get(JAVA_BYTE, 0L) }
        }
    }

    /** kernel32's `FormatMessageW`, linked once; the library stays open with it. */
    private object Windows {
        @JvmField
        val formatMessage: MethodHandle =
            Linker.nativeLinker().downcallHandle(
                SymbolLookup.libraryLookup("kernel32", Arena.global()).find("FormatMessageW").orElseThrow(),
                FunctionDescriptor.of(JAVA_INT, JAVA_INT, ADDRESS, JAVA_INT, JAVA_INT, ADDRESS, JAVA_INT, ADDRESS),
            )

        init {
            Arena.ofConfined().use { it.allocate(JAVA_CHAR).get(JAVA_CHAR, 0L) }
        }
    }

    private const val LONGEST = 1024L
}
