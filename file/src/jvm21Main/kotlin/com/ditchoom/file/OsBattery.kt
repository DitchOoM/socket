package com.ditchoom.file

import java.lang.foreign.Arena
import java.lang.foreign.FunctionDescriptor
import java.lang.foreign.Linker
import java.lang.foreign.MemorySegment
import java.lang.foreign.SymbolLookup
import java.lang.foreign.ValueLayout.ADDRESS
import java.lang.foreign.ValueLayout.JAVA_BOOLEAN
import java.lang.foreign.ValueLayout.JAVA_BYTE
import java.lang.foreign.ValueLayout.JAVA_INT
import java.lang.foreign.ValueLayout.JAVA_LONG
import java.lang.invoke.MethodHandle

/** The battery of a Mac (`IOKit/ps/IOPowerSources.h`) or a Windows machine (`GetSystemPowerStatus`), by foreign calls into the system's own libraries. */
internal object OsBattery {
    init {
        // First of all of java.lang.foreign: see com.ditchoom.io.ForeignMemory.
        MemorySegment.NULL.address().let { }
    }

    private const val NONE = -1
    private const val UNKNOWN = -2

    /** What the battery holds in percent; -1 when there is none, -2 when nobody can say. */
    fun percent(): Int {
        val os = System.getProperty("os.name").orEmpty()
        return try {
            Arena.ofConfined().use { arena ->
                when {
                    os.startsWith("Mac") -> Mac(arena).percent()
                    os.startsWith("Windows") -> windows(arena)
                    else -> UNKNOWN
                }
            }
        } catch (_: Throwable) {
            // No such library or function, or a program that forbids foreign calls (`--illegal-native-access=deny`).
            UNKNOWN
        }
    }

    private fun SymbolLookup.function(
        name: String,
        descriptor: FunctionDescriptor,
    ): MethodHandle = Linker.nativeLinker().downcallHandle(find(name).orElseThrow(), descriptor)

    /** The Windows calls, linked once; the library stays open with them. */
    private object Kernel {
        @JvmField
        val getSystemPowerStatus: MethodHandle =
            SymbolLookup
                .libraryLookup("kernel32", Arena.global())
                .function("GetSystemPowerStatus", FunctionDescriptor.of(JAVA_INT, ADDRESS))

        init {
            Arena.ofConfined().use { it.allocate(1L).get(JAVA_BYTE, 0L) }
        }
    }

    /** The Mac calls, linked once; both frameworks stay open with them. */
    private object Frameworks {
        private val core = framework("CoreFoundation")
        private val io = framework("IOKit")

        private fun framework(name: String) = SymbolLookup.libraryLookup("/System/Library/Frameworks/$name.framework/$name", Arena.global())

        @JvmField
        val release = core.function("CFRelease", FunctionDescriptor.ofVoid(ADDRESS))

        @JvmField
        val dictionaryValue = core.function("CFDictionaryGetValue", FunctionDescriptor.of(ADDRESS, ADDRESS, ADDRESS))

        @JvmField
        val stringOf = core.function("CFStringCreateWithCString", FunctionDescriptor.of(ADDRESS, ADDRESS, ADDRESS, JAVA_INT))

        @JvmField
        val arrayCount = core.function("CFArrayGetCount", FunctionDescriptor.of(JAVA_LONG, ADDRESS))

        @JvmField
        val arrayValue = core.function("CFArrayGetValueAtIndex", FunctionDescriptor.of(ADDRESS, ADDRESS, JAVA_LONG))

        @JvmField
        val equal = core.function("CFEqual", FunctionDescriptor.of(JAVA_BOOLEAN, ADDRESS, ADDRESS))

        @JvmField
        val numberValue = core.function("CFNumberGetValue", FunctionDescriptor.of(JAVA_BOOLEAN, ADDRESS, JAVA_LONG, ADDRESS))

        @JvmField
        val sourcesInfo = io.function("IOPSCopyPowerSourcesInfo", FunctionDescriptor.of(ADDRESS))

        @JvmField
        val sourcesList = io.function("IOPSCopyPowerSourcesList", FunctionDescriptor.of(ADDRESS, ADDRESS))

        @JvmField
        val sourceDescription = io.function("IOPSGetPowerSourceDescription", FunctionDescriptor.of(ADDRESS, ADDRESS, ADDRESS))

        init {
            Arena.ofConfined().use { arena ->
                val room = arena.allocate(JAVA_INT)
                room.set(JAVA_BYTE, 0L, room.get(JAVA_BYTE, 0L))
                room.set(JAVA_INT, 0L, room.get(JAVA_INT, 0L))
            }
        }
    }

    /** Four bytes and two 32-bit times. */
    private const val SYSTEM_POWER_STATUS_SIZE = 12L

    /** `SYSTEM_POWER_STATUS` (`winbase.h`): AC line, battery flag, percentage and a reserved byte, then two 32-bit times. */
    private fun windows(arena: Arena): Int {
        val status = arena.allocate(SYSTEM_POWER_STATUS_SIZE, JAVA_INT.byteSize())
        if (Kernel.getSystemPowerStatus.invokeExact(status) as Int == 0) return UNKNOWN
        val flag = status.get(JAVA_BYTE, 1L).toInt() and 0xFF
        val percent = status.get(JAVA_BYTE, 2L).toInt() and 0xFF
        return when {
            flag == 255 -> UNKNOWN
            flag and 128 != 0 -> NONE
            percent == 255 -> UNKNOWN
            else -> percent
        }
    }

    private class Mac(
        private val arena: Arena,
    ) {
        /** [value], which is ASCII, and a NUL. JDK 21 and 22 name the call that would do it differently. */
        private fun terminated(value: String): MemorySegment {
            val room = arena.allocate(value.length + 1L)
            for (i in value.indices) room.set(JAVA_BYTE, i.toLong(), value[i].code.toByte())
            return room
        }

        private fun text(value: String): MemorySegment =
            Frameworks.stringOf.invokeExact(MemorySegment.NULL, terminated(value), UTF8) as MemorySegment

        private inline fun <T> using(
            owned: MemorySegment,
            block: (MemorySegment) -> T,
        ): T =
            try {
                block(owned)
            } finally {
                if (owned != MemorySegment.NULL) Frameworks.release.invokeExact(owned)
            }

        fun percent(): Int =
            using(Frameworks.sourcesInfo.invokeExact() as MemorySegment) { info ->
                if (info == MemorySegment.NULL) return UNKNOWN
                using(Frameworks.sourcesList.invokeExact(info) as MemorySegment) { sources ->
                    if (sources == MemorySegment.NULL) UNKNOWN else among(sources, info)
                }
            }

        private fun among(
            sources: MemorySegment,
            info: MemorySegment,
        ): Int {
            val count = Frameworks.arrayCount.invokeExact(sources) as Long
            for (i in 0 until count) {
                // Neither is ours to release: both belong to `info`.
                val source =
                    Frameworks.sourceDescription.invokeExact(
                        info,
                        Frameworks.arrayValue.invokeExact(sources, i) as MemorySegment,
                    ) as MemorySegment
                if (source != MemorySegment.NULL && isBattery(source)) return percentOf(source)
            }
            return NONE
        }

        private fun value(
            source: MemorySegment,
            key: String,
        ): MemorySegment = using(text(key)) { Frameworks.dictionaryValue.invokeExact(source, it) as MemorySegment }

        /** The others are what hangs on the Mac: a UPS. */
        private fun isBattery(source: MemorySegment): Boolean {
            val type = value(source, "Type")
            if (type == MemorySegment.NULL) return false
            return using(text("InternalBattery")) { Frameworks.equal.invokeExact(type, it) as Boolean }
        }

        private fun percentOf(source: MemorySegment): Int {
            val now = number(value(source, "Current Capacity"))
            val most = number(value(source, "Max Capacity"))
            return if (now < 0 || most <= 0) UNKNOWN else (now.toLong() * 100 / most).toInt()
        }

        private fun number(value: MemorySegment): Int {
            if (value == MemorySegment.NULL) return UNKNOWN
            val into = arena.allocate(JAVA_INT)
            return if (Frameworks.numberValue.invokeExact(value, INT, into) as Boolean) into.get(JAVA_INT, 0L) else UNKNOWN
        }

        private companion object {
            /** `kCFStringEncodingUTF8`. */
            const val UTF8 = 0x08000100

            /** `kCFNumberIntType`. */
            const val INT = 9L
        }
    }
}
